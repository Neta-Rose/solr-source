package com.example.solr.reindex;

import com.example.solr.reindex.cluster.Clusters;
import com.example.solr.reindex.source.Snapshots;
import com.example.solr.reindex.target.JobState;
import com.example.solr.reindex.target.Worker;
import java.io.Closeable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.apache.solr.common.util.ExecutorUtil;
import org.apache.solr.common.util.SolrNamedThreadFactory;
import org.apache.solr.core.CoreContainer;

/** Services shared by every reindex handler on one Solr node, kept in the node's object cache. */
public final class ReindexNode implements Closeable {

  private final CoreContainer container;
  private final ExecutorService threads =
      ExecutorUtil.newMDCAwareCachedThreadPool(new SolrNamedThreadFactory("reindex"));
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(new SolrNamedThreadFactory("reindex-expiry"));
  private final Snapshots snapshots = new Snapshots();
  private final ConcurrentMap<String, Worker> workers = new ConcurrentHashMap<>();
  private final Clusters clusters;
  private final JobState jobs;
  private final ScheduledFuture<?> expiry;

  private ReindexNode(CoreContainer container) {
    this.container = container;
    this.clusters = new Clusters(container);
    this.jobs =
        new JobState(container.getZkController().getSolrCloudManager().getDistribStateManager());
    this.expiry = scheduler.scheduleWithFixedDelay(snapshots::expire, 1, 1, TimeUnit.MINUTES);
  }

  static ReindexNode of(CoreContainer container) {
    return container
        .getObjectCache()
        .computeIfAbsent(
            ReindexNode.class.getName(), ReindexNode.class, key -> new ReindexNode(container));
  }

  /** Runs tasks as Solr server threads, so requests to this cluster carry the node's identity. */
  public Executor executor() {
    return task ->
        threads.execute(
            () -> {
              ExecutorUtil.setServerThreadFlag(true);
              try {
                task.run();
              } finally {
                ExecutorUtil.setServerThreadFlag(false);
              }
            });
  }

  public CoreContainer container() {
    return container;
  }

  public Snapshots snapshots() {
    return snapshots;
  }

  public ConcurrentMap<String, Worker> workers() {
    return workers;
  }

  public Clusters clusters() {
    return clusters;
  }

  public JobState jobs() {
    return jobs;
  }

  @Override
  public void close() {
    workers.values().forEach(Worker::abort);
    expiry.cancel(false);
    ExecutorUtil.shutdownAndAwaitTermination(scheduler);
    ExecutorUtil.shutdownAndAwaitTermination(threads);
    snapshots.close();
    clusters.close();
  }
}
