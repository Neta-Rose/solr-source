package com.example.solr.reindex;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.SolrZkClient;
import org.apache.solr.common.util.Utils;
import org.apache.zookeeper.CreateMode;
import org.apache.zookeeper.KeeperException;

@RequiredArgsConstructor
final class JobStore {

  static final String LOST = "LOST";

  private static final String ROOT = "/reindex";

  private final SolrZkClient zk;

  void claim(String collection, String job, Map<String, Object> record) {
    zookeeper(
        () -> {
          if (!zk.exists(base(collection))) {
            zk.makePath(base(collection), false);
          }
          try {
            zk.create(
                owner(collection), job.getBytes(StandardCharsets.UTF_8), CreateMode.EPHEMERAL);
          } catch (KeeperException.NodeExistsException e) {
            throw new SolrException(
                ErrorCode.CONFLICT, "A reindex job is already running on " + collection);
          }
          try {
            if (zk.exists(abort(collection))) {
              zk.delete(abort(collection), -1);
            }
            zk.setData(base(collection), Utils.toJSON(record), -1);
          } catch (KeeperException | RuntimeException e) {
            zk.delete(owner(collection), -1);
            throw e;
          }
          return null;
        });
  }

  void save(String collection, String job, Map<String, Object> record) {
    zookeeper(
        () -> {
          if (owns(collection, job)) {
            zk.setData(base(collection), Utils.toJSON(record), -1);
          }
          return null;
        });
  }

  void release(String collection, String job) {
    zookeeper(
        () -> {
          if (owns(collection, job)) {
            zk.delete(owner(collection), -1);
          }
          return null;
        });
  }

  Optional<Map<String, Object>> load(String collection) {
    return zookeeper(
        () -> {
          if (!zk.exists(base(collection))) {
            return Optional.empty();
          }
          byte[] data = zk.getData(base(collection), null, null);
          if (data == null || data.length == 0) {
            return Optional.empty();
          }
          @SuppressWarnings("unchecked")
          Map<String, Object> record =
              new LinkedHashMap<>((Map<String, Object>) Utils.fromJSON(data));
          boolean owned = runningJob(collection).filter(record.get("id")::equals).isPresent();
          record.put("owned", owned);
          if (!owned && JobRecord.State.RUNNING.name().equals(record.get(Wire.STATE))) {
            record.put(Wire.STATE, LOST);
          }
          return Optional.of(record);
        });
  }

  boolean requestAbort(String collection) {
    return zookeeper(
        () -> {
          Optional<String> job = runningJob(collection);
          if (job.isEmpty()) {
            return false;
          }
          try {
            zk.create(
                abort(collection),
                job.get().getBytes(StandardCharsets.UTF_8),
                CreateMode.PERSISTENT);
          } catch (KeeperException.NodeExistsException e) {
            zk.setData(abort(collection), job.get().getBytes(StandardCharsets.UTF_8), -1);
          }
          return true;
        });
  }

  Map<String, Long> shardTerms(String collection, String shard) {
    return zookeeper(
        () -> {
          String path = "/collections/" + collection + "/terms/" + shard;
          if (!zk.exists(path)) {
            return Map.of();
          }
          @SuppressWarnings("unchecked")
          Map<String, Object> raw =
              (Map<String, Object>) Utils.fromJSON(zk.getData(path, null, null));
          Map<String, Long> terms = new LinkedHashMap<>();
          raw.forEach((replica, term) -> terms.put(replica, ((Number) term).longValue()));
          return terms;
        });
  }

  boolean busy(String collection) {
    return zookeeper(() -> runningJob(collection).isPresent());
  }

  boolean ownedBy(String collection, String job) {
    return zookeeper(() -> owns(collection, job));
  }

  boolean wanted(String collection, String job) {
    return zookeeper(() -> owns(collection, job) && !abortRequested(collection, job));
  }

  private boolean abortRequested(String collection, String job)
      throws KeeperException, InterruptedException {
    try {
      return job.equals(
          new String(zk.getData(abort(collection), null, null), StandardCharsets.UTF_8));
    } catch (KeeperException.NoNodeException e) {
      return false;
    }
  }

  private boolean owns(String collection, String job) throws KeeperException, InterruptedException {
    return runningJob(collection).filter(job::equals).isPresent();
  }

  private Optional<String> runningJob(String collection)
      throws KeeperException, InterruptedException {
    try {
      return Optional.of(
          new String(zk.getData(owner(collection), null, null), StandardCharsets.UTF_8));
    } catch (KeeperException.NoNodeException e) {
      return Optional.empty();
    }
  }

  private static String base(String collection) {
    return ROOT + "/" + collection;
  }

  private static String owner(String collection) {
    return base(collection) + "/owner";
  }

  private static String abort(String collection) {
    return base(collection) + "/abort";
  }

  private static <T> T zookeeper(ZkCall<T> call) {
    try {
      return call.run();
    } catch (KeeperException e) {
      throw new SolrException(ErrorCode.SERVER_ERROR, "ZooKeeper failure", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SolrException(ErrorCode.SERVER_ERROR, "Interrupted talking to ZooKeeper", e);
    }
  }

  @FunctionalInterface
  private interface ZkCall<T> {
    T run() throws KeeperException, InterruptedException;
  }
}
