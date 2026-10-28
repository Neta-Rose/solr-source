package com.example.solr.reindex.target;

import com.example.solr.reindex.ReindexNode;
import com.example.solr.reindex.ReindexRequest;
import com.example.solr.reindex.ReindexRequest.Mode;
import com.example.solr.reindex.cluster.Clusters.Cluster;
import com.example.solr.reindex.cluster.Clusters.Credentials;
import com.example.solr.reindex.cluster.Clusters.Source;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.cloud.Slice;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.schema.IndexSchema;

/**
 * Runs one job from the node that received start: preflight, one pinned snapshot per source shard,
 * one worker per source shard spread over the target nodes, then verification. Progress and resume
 * cursors are kept in ZooKeeper.
 */
public final class Coordinator implements Runnable {

  private static final Duration POLL = Duration.ofSeconds(1);
  private static final Duration REPLICA_WAIT = Duration.ofMinutes(30);
  private static final Duration LEASE = Duration.ofMinutes(10);

  private record Pin(Replica replica, String snapshot, boolean nested, List<?> unreadable) {}

  private final ReindexNode node;
  private final String id = UUID.randomUUID().toString();
  private final String collection;
  private final ReindexRequest request;
  private final Source sourceSpec;
  private final Cluster local;
  private final Cluster source;
  private final Map<String, Object> previous;
  private final Map<String, Object> record = new LinkedHashMap<>();

  public Coordinator(
      ReindexNode node,
      String collection,
      ReindexRequest request,
      Source sourceSpec,
      Optional<Map<String, Object>> previous) {
    this.node = node;
    this.collection = collection;
    this.request = request;
    this.sourceSpec = sourceSpec;
    this.local = node.clusters().local();
    this.source = node.clusters().connect(sourceSpec);
    this.previous = previous.orElse(Map.of());
    require(
        !(sourceSpec.zkHost().isEmpty() && sourceCollectionName().equals(collection)),
        "source and target are the same collection");
  }

  /** Claims the collection, records the job as running and runs it in the background. */
  public String start() {
    if (!node.jobs().claim(collection, id)) {
      throw new SolrException(ErrorCode.CONFLICT, "A reindex job is already running");
    }
    record.put("id", id);
    record.put(JobState.STATE, "RUNNING");
    record.put("mode", request.mode().name());
    record.put("request", request.toMap());
    record.put("started", Instant.now().toString());
    node.jobs().save(collection, record);
    node.executor().execute(this);
    return id;
  }

  @Override
  public void run() {
    try {
      restoreFollowers(previousDropped());
      boolean mirror = request.mode() == Mode.MIRROR;
      if (mirror && !Mirror.sameLayout(sourceCollection(), targetCollection())) {
        record.put("fallback", "the shard layouts differ, so mirror runs as reprocess");
      }
      Map<String, Object> result =
          mirror && !record.containsKey("fallback") ? new Mirror(this).run() : copy();
      finish("SUCCEEDED", result, "");
    } catch (CancellationException e) {
      finish("ABORTED", Map.of(), "");
    } catch (RuntimeException e) {
      finish("FAILED", Map.of(), describe(e));
    } finally {
      node.jobs().release(collection, id);
    }
  }

  private Map<String, Object> copy() {
    boolean fresh = request.mode() != Mode.REPAIR && !request.resume();
    if (fresh) {
      require(count(local, collection, "*:*", List.of()) == 0, "reprocess needs an empty target");
    }
    Map<String, Pin> pins = new LinkedHashMap<>();
    try {
      List<Slice> slices = new ArrayList<>(sourceCollection().getActiveSlices());
      for (int i = 0; i < slices.size(); i++) {
        pins.put(slices.get(i).getName(), pin(slices.get(i), i));
      }
      pins.values().stream()
          .filter(pin -> request.mode() != Mode.REPAIR && !request.allowLossy())
          .flatMap(pin -> pin.unreadable().stream())
          .findAny()
          .ifPresent(
              field -> {
                throw new SolrException(
                    ErrorCode.BAD_REQUEST,
                    "Source field "
                        + field
                        + " is neither stored nor docValues; set allowLossy=true");
              });
      long expected = pins.values().stream().mapToLong(this::scopeCount).sum();
      List<Map<String, Object>> dropped =
          request.rebuildReplicas() && fresh ? dropFollowers() : List.of();
      try {
        runWorkers(pins, fresh);
        local.call(
            collection, new UpdateRequest().setAction(UpdateRequest.ACTION.COMMIT, true, true));
      } finally {
        restoreFollowers(dropped);
      }
      if (fresh) {
        boolean nested = pins.values().stream().anyMatch(Pin::nested);
        long copied = count(local, collection, "*:*", nested ? List.of(rootsOnly()) : List.of());
        require(
            copied == expected, "verification failed: expected " + expected + ", found " + copied);
      }
      return totals();
    } finally {
      pins.values().forEach(this::unpin);
    }
  }

  private void runWorkers(Map<String, Pin> pins, boolean fresh) {
    List<Replica> runners = runners();
    Map<String, Replica> assigned = new LinkedHashMap<>();
    pins.forEach(
        (shard, pin) -> {
          Replica runner = runners.get(assigned.size() % runners.size());
          ModifiableSolrParams params = new ModifiableSolrParams(request.params());
          params.add(
              new Worker.Assignment(
                      id,
                      shard,
                      pin.replica().getBaseUrl(),
                      pin.replica().getCoreName(),
                      pin.snapshot(),
                      pin.nested(),
                      fresh,
                      resumeCursor(shard))
                  .toParams());
          params.set("command", "work");
          local.post(runner, Worker.HANDLER, params);
          assigned.put(shard, runner);
        });
    Map<String, Object> shards = new LinkedHashMap<>();
    record.put("shards", shards);
    poll(
        () -> {
          assigned.forEach(
              (shard, runner) -> {
                if (!shards.containsKey(shard) || "RUNNING".equals(state(shards.get(shard)))) {
                  shards.put(shard, workerStatus(runner, shard));
                }
              });
          node.jobs().save(collection, record);
          List<String> states = shards.values().stream().map(Coordinator::state).toList();
          if (states.contains("FAILED") || states.contains("ABORTED")) {
            assigned.forEach((shard, runner) -> workerCommand(runner, shard, "work.abort"));
            throw new SolrException(ErrorCode.SERVER_ERROR, "A worker failed: " + shards);
          }
          return states.stream().allMatch("DONE"::equals);
        },
        () -> assigned.forEach((shard, runner) -> workerCommand(runner, shard, "work.abort")));
  }

  private Pin pin(Slice slice, int index) {
    List<Replica> replicas =
        slice.getReplicas().stream()
            .filter(r -> r.isActive(source.liveNodes()))
            .collect(Collectors.toList());
    require(!replicas.isEmpty(), "No active replica for source shard " + slice.getName());
    Replica replica = replicas.get(index % replicas.size());
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("command", "snapshot.pin");
    params.set("lease", String.valueOf(LEASE.toSeconds()));
    NamedList<Object> pinned = source.post(replica, Worker.HANDLER, params);
    return new Pin(
        replica,
        (String) pinned.get("snapshot"),
        Boolean.TRUE.equals(pinned.get("nested")),
        (List<?>) pinned.get("unreadable"));
  }

  private void unpin(Pin pin) {
    try {
      ModifiableSolrParams params = new ModifiableSolrParams();
      params.set("command", "snapshot.release");
      params.set("snapshot", pin.snapshot());
      source.post(pin.replica(), Worker.HANDLER, params);
    } catch (RuntimeException e) {
      record.put("warning", "Could not release a source snapshot; it expires on its own");
    }
  }

  private long scopeCount(Pin pin) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("command", "snapshot.select");
    params.set("snapshot", pin.snapshot());
    params.set(CommonParams.Q, request.query());
    request.filters().forEach(filter -> params.add(CommonParams.FQ, filter));
    if (pin.nested()) {
      params.add(CommonParams.FQ, rootsOnly());
    }
    params.set(CommonParams.ROWS, 0);
    params.set(CommonParams.DISTRIB, false);
    QueryResponse response = new QueryResponse();
    response.setResponse(source.post(pin.replica(), Worker.HANDLER, params));
    return response.getResults().getNumFound();
  }

  private List<Map<String, Object>> dropFollowers() {
    List<Map<String, Object>> dropped =
        targetCollection().getActiveSlices().stream()
            .flatMap(
                slice ->
                    slice.getReplicas().stream()
                        .filter(r -> !r.equals(slice.getLeader()))
                        .map(
                            r ->
                                Map.<String, Object>of(
                                    "shard", slice.getName(),
                                    "node", r.getNodeName(),
                                    "type", r.getType().name(),
                                    "name", r.getName())))
            .toList();
    record.put("dropped", dropped);
    node.jobs().save(collection, record);
    dropped.forEach(
        r ->
            local.call(
                collection,
                CollectionAdminRequest.deleteReplica(
                    collection, (String) r.get("shard"), (String) r.get("name"))));
    return dropped;
  }

  private void restoreFollowers(List<Map<String, Object>> dropped) {
    if (dropped.isEmpty()) {
      return;
    }
    dropped.forEach(
        r ->
            local.call(
                collection,
                CollectionAdminRequest.addReplicaToShard(
                        collection,
                        (String) r.get("shard"),
                        Replica.Type.valueOf((String) r.get("type")))
                    .setNode((String) r.get("node"))));
    awaitConsistentReplicas();
    record.remove("dropped");
    node.jobs().save(collection, record);
  }

  /** Waits until every replica is active and holds as many documents as its shard leader. */
  void awaitConsistentReplicas() {
    long deadline = System.nanoTime() + REPLICA_WAIT.toNanos();
    poll(
        () -> {
          require(System.nanoTime() < deadline, "replicas did not catch up within " + REPLICA_WAIT);
          DocCollection target = targetCollection();
          return target.getActiveSlices().stream()
              .allMatch(
                  slice ->
                      slice.getReplicas().stream()
                          .allMatch(
                              r ->
                                  r.isActive(local.liveNodes())
                                      && coreCount(r) == coreCount(slice.getLeader())));
        },
        () -> {});
  }

  void poll(BooleanSupplier done, Runnable onAbort) {
    while (!done.getAsBoolean()) {
      if (node.jobs().abortRequested(collection)) {
        onAbort.run();
        throw new CancellationException("aborted");
      }
      try {
        TimeUnit.MILLISECONDS.sleep(POLL.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new CancellationException("interrupted");
      }
    }
  }

  void poll(BooleanSupplier done) {
    poll(done, () -> {});
  }

  CompletableFuture<Void> async(Runnable task) {
    return CompletableFuture.runAsync(task, node.executor());
  }

  long count(Cluster cluster, String target, String query, List<String> filters) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(CommonParams.Q, query);
    filters.forEach(filter -> params.add(CommonParams.FQ, filter));
    params.set(CommonParams.ROWS, 0);
    QueryResponse response = new QueryResponse();
    response.setResponse(cluster.call(target, new QueryRequest(params)));
    return response.getResults().getNumFound();
  }

  void require(boolean condition, String message) {
    if (!condition) {
      throw new SolrException(ErrorCode.BAD_REQUEST, message);
    }
  }

  DocCollection sourceCollection() {
    return source
        .collection(sourceCollectionName())
        .orElseThrow(
            () ->
                new SolrException(
                    ErrorCode.BAD_REQUEST, "No source collection " + sourceCollectionName()));
  }

  DocCollection targetCollection() {
    return local.collection(collection).orElseThrow();
  }

  Cluster local() {
    return local;
  }

  String collection() {
    return collection;
  }

  ReindexRequest request() {
    return request;
  }

  Optional<Credentials> credentials() {
    return sourceSpec.credentials();
  }

  static String describe(Throwable error) {
    Throwable cause =
        error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    return cause.getCause() == null
        ? String.valueOf(cause.getMessage())
        : cause.getMessage() + " (" + SolrException.getRootCause(cause) + ")";
  }

  private String sourceCollectionName() {
    return request.sourceCollection(collection);
  }

  private long coreCount(Replica replica) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(CommonParams.Q, "*:*");
    params.set(CommonParams.ROWS, 0);
    params.set(CommonParams.DISTRIB, false);
    QueryResponse response = new QueryResponse();
    response.setResponse(local.call(replica, new QueryRequest(params)));
    return response.getResults().getNumFound();
  }

  private List<Replica> runners() {
    return targetCollection().getActiveSlices().stream()
        .flatMap(slice -> slice.getReplicas().stream())
        .filter(r -> r.isActive(local.liveNodes()))
        .collect(Collectors.toMap(Replica::getNodeName, r -> r, (a, b) -> a, LinkedHashMap::new))
        .values()
        .stream()
        .toList();
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> workerStatus(Replica runner, String shard) {
    Object status = workerCommand(runner, shard, "work.status").get("status");
    Map<String, Object> map = new LinkedHashMap<>();
    if (status instanceof NamedList<?> list) {
      list.forEach(map::put);
    } else {
      map.putAll((Map<String, Object>) status);
    }
    return map;
  }

  private NamedList<Object> workerCommand(Replica runner, String shard, String command) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("command", command);
    params.set("job", id);
    params.set("shard", shard);
    return local.post(runner, Worker.HANDLER, params);
  }

  private String resumeCursor(String shard) {
    return Optional.of(previous)
        .filter(p -> request.resume())
        .map(p -> (Map<?, ?>) p.get("shards"))
        .map(shards -> (Map<?, ?>) shards.get(shard))
        .map(status -> (String) status.get("cursor"))
        .orElse("*");
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> previousDropped() {
    return (List<Map<String, Object>>) previous.getOrDefault("dropped", List.of());
  }

  private Map<String, Object> totals() {
    Map<String, Object> totals = new LinkedHashMap<>();
    ((Map<?, ?>) record.getOrDefault("shards", Map.of()))
        .values()
        .forEach(
            status ->
                ((Map<?, ?>) status)
                    .forEach(
                        (key, value) -> {
                          if (value instanceof Number n) {
                            totals.merge(
                                (String) key, n.longValue(), (a, b) -> (Long) a + (Long) b);
                          }
                        }));
    return totals;
  }

  private void finish(String state, Map<String, Object> result, String error) {
    record.put(JobState.STATE, state);
    record.put("result", result);
    record.put("finished", Instant.now().toString());
    if (!error.isEmpty()) {
      record.put("error", error);
    }
    node.jobs().save(collection, record);
  }

  private static String state(Object status) {
    return (String) ((Map<?, ?>) status).get(JobState.STATE);
  }

  private static String rootsOnly() {
    return "-" + IndexSchema.NEST_PATH_FIELD_NAME + ":*";
  }
}
