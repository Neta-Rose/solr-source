package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.apache.solr.client.solrj.impl.HttpSolrClientBase;
import org.apache.solr.client.solrj.impl.ZkClientClusterStateProvider;
import org.apache.solr.common.cloud.ClusterState;
import org.apache.solr.common.util.ExecutorUtil;
import org.apache.solr.common.util.SolrNamedThreadFactory;
import org.apache.solr.core.CoreContainer;
import org.apache.solr.core.SolrCore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class NodeServices implements Closeable {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final String KEY = NodeServices.class.getName();
  private static final Duration REMOTE_IDLE = ReindexRequest.MAX_LEASE.plusHours(1);
  private static final Duration LEFTOVER_AGE = Duration.ofHours(1);
  private static final int MAX_IO_THREADS = 512;

  private final CoreContainer container;
  private final ExecutorService io =
      new ThreadPoolExecutor(
          0,
          MAX_IO_THREADS,
          1,
          TimeUnit.MINUTES,
          new SynchronousQueue<>(),
          serverThreads("reindex-io-"),
          new ThreadPoolExecutor.CallerRunsPolicy());
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          new SolrNamedThreadFactory("reindex-housekeeping"));
  private final SourceSnapshots snapshots = new SourceSnapshots();
  private final TargetTasks tasks;
  private final ConcurrentMap<SourceSpec, RemoteSource> remotes = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, Thread> jobs = new ConcurrentHashMap<>();
  private final List<ScheduledFuture<?>> housekeeping;

  private NodeServices(CoreContainer container) {
    this.container = container;
    this.tasks = new TargetTasks(container, io, snapshots);
    this.housekeeping =
        List.of(
            scheduler.scheduleWithFixedDelay(guard(snapshots::expire), 30, 30, TimeUnit.SECONDS),
            scheduler.scheduleWithFixedDelay(guard(tasks::abandonUnwanted), 2, 2, TimeUnit.SECONDS),
            scheduler.scheduleWithFixedDelay(guard(tasks::evict), 10, 10, TimeUnit.MINUTES),
            scheduler.scheduleWithFixedDelay(guard(this::sweepLeftovers), 15, 60, TimeUnit.MINUTES),
            scheduler.scheduleWithFixedDelay(
                guard(this::closeIdleRemotes), 30, 30, TimeUnit.MINUTES));
  }

  static NodeServices of(CoreContainer container) {
    return container
        .getObjectCache()
        .computeIfAbsent(KEY, NodeServices.class, key -> new NodeServices(container));
  }

  CoreContainer container() {
    return container;
  }

  ExecutorService io() {
    return io;
  }

  SourceSnapshots snapshots() {
    return snapshots;
  }

  TargetTasks tasks() {
    return tasks;
  }

  JobStore jobStore() {
    return new JobStore(container.getZkController().getSolrCloudManager().getDistribStateManager());
  }

  Rpc local(String handler) {
    return new Rpc(container.getDefaultHttpSolrClient(), io, handler);
  }

  Supplier<ClusterState> localState() {
    return () -> container.getZkController().getZkStateReader().getClusterState();
  }

  Rpc source(SourceSpec spec) {
    return spec.local() ? local(spec.handler()) : remote(spec).rpc(spec.handler());
  }

  Supplier<ClusterState> sourceState(SourceSpec spec) {
    return spec.local() ? localState() : remote(spec)::clusterState;
  }

  void resync(String collection, String shard, String leader, Set<String> followers) {
    container
        .getZkController()
        .getShardTerms(collection, shard)
        .ensureTermsIsHigher(leader, followers);
  }

  void launch(String job, Runnable work) {
    Thread thread =
        daemon(
            "reindex-job-" + job,
            () -> {
              ExecutorUtil.setServerThreadFlag(true);
              try {
                work.run();
              } finally {
                jobs.remove(job);
              }
            });
    jobs.put(job, thread);
    thread.start();
  }

  void releaseFor(SolrCore core) {
    snapshots.releaseFor(core);
  }

  @Override
  public void close() {
    housekeeping.forEach(task -> task.cancel(false));
    jobs.values().forEach(Thread::interrupt);
    tasks.close();
    snapshots.close();
    ExecutorUtil.shutdownAndAwaitTermination(scheduler);
    io.shutdownNow();
    List.copyOf(remotes.values()).forEach(RemoteSource::close);
  }

  private RemoteSource remote(SourceSpec spec) {
    RemoteSource remote =
        remotes.computeIfAbsent(spec.connectionKey(), key -> RemoteSource.open(key, io));
    remote.touch();
    return remote;
  }

  private void closeIdleRemotes() {
    Instant cutoff = Instant.now().minus(REMOTE_IDLE);
    remotes.forEach(
        (key, remote) -> {
          if (remote.lastUsed().isBefore(cutoff) && remotes.remove(key, remote)) {
            log.info("Closing idle connection to source cluster {}", key.zkHost().orElse(""));
            remote.close();
          }
        });
  }

  private void sweepLeftovers() {
    JobStore store = jobStore();
    container.getLoadedCoreNames().stream()
        .filter(name -> !tasks.busy(name))
        .forEach(
            name -> {
              try (SolrCore core = container.getCore(name)) {
                if (core != null) {
                  sweep(core, store);
                }
              }
            });
  }

  private static void sweep(SolrCore core, JobStore store) {
    String collection = core.getCoreDescriptor().getCollectionName();
    try {
      if (store.busy(collection)) {
        return;
      }
      MirrorShard.sweep(core, LEFTOVER_AGE);
      for (String job : CopyLedger.jobs(core).toList()) {
        log.info("Removing copy ledger of finished reindex job {} on {}", job, core.getName());
        CopyLedger.discard(core, job);
      }
    } catch (IOException | RuntimeException e) {
      log.warn("Could not sweep reindex leftovers on {}", core.getName(), e);
    }
  }

  private static ThreadFactory serverThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return task ->
        daemon(
            prefix + counter.getAndIncrement(),
            () -> {
              ExecutorUtil.setServerThreadFlag(true);
              task.run();
            });
  }

  private static Thread daemon(String name, Runnable task) {
    Thread thread = new Thread(task, name);
    thread.setDaemon(true);
    return thread;
  }

  private static Runnable guard(Runnable task) {
    return () -> {
      try {
        task.run();
      } catch (RuntimeException e) {
        log.warn("Reindex housekeeping failed", e);
      }
    };
  }

  private record RemoteSource(
      ZkClientClusterStateProvider provider,
      HttpSolrClientBase client,
      ExecutorService io,
      AtomicReference<Instant> used) {

    void touch() {
      used.set(Instant.now());
    }

    Instant lastUsed() {
      return used.get();
    }

    static RemoteSource open(SourceSpec spec, ExecutorService io) {
      ZkClientClusterStateProvider provider =
          new ZkClientClusterStateProvider(spec.zkServers(), spec.zkChroot().orElse(null));
      try {
        provider.connect();
        var builder =
            Platform.httpClient()
                .withConnectionTimeout(15, TimeUnit.SECONDS)
                .withIdleTimeout(5, TimeUnit.MINUTES)
                .withRequestTimeout(10, TimeUnit.MINUTES);
        spec.credentials()
            .ifPresent(
                credentials ->
                    builder.withBasicAuthCredentials(credentials.user(), credentials.password()));
        return new RemoteSource(
            provider, builder.build(), io, new AtomicReference<>(Instant.now()));
      } catch (RuntimeException e) {
        try {
          provider.close();
        } catch (IOException suppressed) {
          e.addSuppressed(suppressed);
        }
        throw e;
      }
    }

    ClusterState clusterState() {
      touch();
      return provider.getClusterState();
    }

    Rpc rpc(String handler) {
      return new Rpc(client, io, handler, this::touch);
    }

    void close() {
      try {
        client.close();
        provider.close();
      } catch (IOException | RuntimeException e) {
        log.warn("Failed to close source cluster connection", e);
      }
    }
  }
}
