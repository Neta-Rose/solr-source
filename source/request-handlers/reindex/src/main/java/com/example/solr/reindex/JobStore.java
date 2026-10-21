package com.example.solr.reindex;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.SolrZkClient;
import org.apache.solr.common.util.Utils;
import org.apache.zookeeper.CreateMode;
import org.apache.zookeeper.KeeperException;

final class JobStore {

  private static final String ROOT = "/reindex";

  private final SolrZkClient zk;

  JobStore(SolrZkClient zk) {
    this.zk = zk;
  }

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
          if (zk.exists(abort(collection))) {
            zk.delete(abort(collection), -1);
          }
          zk.setData(base(collection), Utils.toJSON(record), -1);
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
          Optional<String> runningJob = runningJob(collection);
          record.put("owned", runningJob.filter(record.get("id")::equals).isPresent());
          return Optional.of(record);
        });
  }

  boolean requestAbort(String collection) {
    return zookeeper(
        () -> {
          if (runningJob(collection).isEmpty()) {
            return false;
          }
          try {
            zk.create(abort(collection), new byte[0], CreateMode.PERSISTENT);
          } catch (KeeperException.NodeExistsException e) {
            return true;
          }
          return true;
        });
  }

  boolean wanted(String collection, String job) {
    return zookeeper(() -> owns(collection, job) && !zk.exists(abort(collection)));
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
