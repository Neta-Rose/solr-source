package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.apache.solr.client.solrj.impl.ZkClientClusterStateProvider;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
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

  private final CoreContainer container;
  private final ExecutorService io = Executors.newThreadPerTaskExecutor(serverThreads());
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
            scheduler.scheduleWithFixedDelay(guard(tasks::evict), 10, 10, TimeUnit.MINUTES));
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
    return new JobStore(container.getZkController().getZkClient());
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

  void launch(String job, Runnable work) {
    Thread thread =
        Thread.ofVirtual()
            .name("reindex-job-" + job)
            .unstarted(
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
    return remotes.computeIfAbsent(spec.connectionKey(), key -> RemoteSource.open(key, io));
  }

  private static ThreadFactory serverThreads() {
    ThreadFactory virtual = Thread.ofVirtual().name("reindex-io-", 0).factory();
    return task ->
        virtual.newThread(
            () -> {
              ExecutorUtil.setServerThreadFlag(true);
              task.run();
            });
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
      ZkClientClusterStateProvider provider, HttpJettySolrClient client, ExecutorService io) {

    static RemoteSource open(SourceSpec spec, ExecutorService io) {
      ZkClientClusterStateProvider provider =
          new ZkClientClusterStateProvider(spec.zkServers(), spec.zkChroot().orElse(null));
      try {
        provider.connect();
        HttpJettySolrClient.Builder builder =
            new HttpJettySolrClient.Builder()
                .withConnectionTimeout(15, TimeUnit.SECONDS)
                .withIdleTimeout(5, TimeUnit.MINUTES)
                .withRequestTimeout(10, TimeUnit.MINUTES);
        spec.credentials()
            .ifPresent(
                credentials ->
                    builder.withBasicAuthCredentials(credentials.user(), credentials.password()));
        return new RemoteSource(provider, builder.build(), io);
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
      return provider.getClusterState();
    }

    Rpc rpc(String handler) {
      return new Rpc(client, io, handler);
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
