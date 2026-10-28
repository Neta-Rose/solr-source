package com.example.solr.reindex.target;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.apache.solr.client.solrj.cloud.AlreadyExistsException;
import org.apache.solr.client.solrj.cloud.DistribStateManager;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.util.Utils;
import org.apache.zookeeper.CreateMode;

/** One job record per target collection in ZooKeeper; an ephemeral lock marks the running job. */
public final class JobState {

  public static final String STATE = "state";

  private final DistribStateManager zk;

  public JobState(DistribStateManager zk) {
    this.zk = zk;
  }

  public boolean claim(String collection, String job) {
    return call(
        () -> {
          if (!zk.hasData(base(collection))) {
            zk.makePath(base(collection));
          }
          try {
            zk.createData(lock(collection), bytes(job), CreateMode.EPHEMERAL);
          } catch (AlreadyExistsException e) {
            return owner(collection).filter(job::equals).isPresent();
          }
          if (zk.hasData(abort(collection))) {
            zk.removeData(abort(collection), -1);
          }
          return true;
        });
  }

  public void save(String collection, Map<String, Object> record) {
    call(
        () -> {
          zk.setData(base(collection), Utils.toJSON(record), -1);
          return null;
        });
  }

  @SuppressWarnings("unchecked")
  public Optional<Map<String, Object>> load(String collection) {
    return call(
        () -> {
          byte[] data;
          try {
            data = zk.getData(base(collection)).getData();
          } catch (NoSuchElementException e) {
            return Optional.empty();
          }
          if (data == null || data.length == 0) {
            return Optional.empty();
          }
          Map<String, Object> record =
              new LinkedHashMap<>((Map<String, Object>) Utils.fromJSON(data));
          if ("RUNNING".equals(record.get(STATE)) && owner(collection).isEmpty()) {
            record.put(STATE, "LOST");
          }
          return Optional.of(record);
        });
  }

  public boolean owns(String collection, String job) {
    return call(() -> owner(collection).filter(job::equals).isPresent());
  }

  public void release(String collection, String job) {
    call(
        () -> {
          if (owner(collection).filter(job::equals).isPresent()) {
            zk.removeData(lock(collection), -1);
          }
          return null;
        });
  }

  public boolean requestAbort(String collection) {
    return call(
        () -> {
          if (owner(collection).isEmpty()) {
            return false;
          }
          try {
            zk.createData(abort(collection), new byte[0], CreateMode.PERSISTENT);
          } catch (AlreadyExistsException ignored) {
            // already requested
          }
          return true;
        });
  }

  public boolean abortRequested(String collection) {
    return call(() -> zk.hasData(abort(collection)));
  }

  private Optional<String> owner(String collection) throws Exception {
    try {
      return Optional.of(
          new String(zk.getData(lock(collection)).getData(), StandardCharsets.UTF_8));
    } catch (NoSuchElementException e) {
      return Optional.empty();
    }
  }

  private static String base(String collection) {
    return "/reindex/" + collection;
  }

  private static String lock(String collection) {
    return base(collection) + "/lock";
  }

  private static String abort(String collection) {
    return base(collection) + "/abort";
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static <T> T call(ZkCall<T> call) {
    try {
      return call.run();
    } catch (RuntimeException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SolrException(ErrorCode.SERVER_ERROR, "Interrupted talking to ZooKeeper", e);
    } catch (Exception e) {
      throw new SolrException(ErrorCode.SERVER_ERROR, "ZooKeeper failure", e);
    }
  }

  private interface ZkCall<T> {
    T run() throws Exception;
  }
}
