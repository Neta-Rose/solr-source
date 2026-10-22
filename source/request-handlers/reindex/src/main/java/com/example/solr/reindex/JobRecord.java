package com.example.solr.reindex;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class JobRecord {

  static final String READ_ONLY_HELD = "readOnlyHeld";
  static final String INSTALLS = "mirrorInstalls";
  static final String DROPPED = "droppedReplicas";

  enum State {
    RUNNING,
    SUCCEEDED,
    FAILED,
    ABORTED
  }

  private final String id;
  private final String collection;
  private final String node;
  private final ReindexRequest request;
  private final Instant started = Instant.now();
  private final Map<String, Map<String, Object>> shards = new ConcurrentHashMap<>();
  private volatile State state = State.RUNNING;
  private volatile String phase = "planning";
  private volatile Instant phaseStarted = started;
  private final Map<String, Long> timings = new ConcurrentHashMap<>();
  private volatile Map<String, Object> result = Map.of();
  private volatile String error;
  private volatile boolean readOnlyHeld;
  private volatile List<Map<String, Object>> installs = List.of();
  private volatile List<Map<String, Object>> dropped = List.of();

  String id() {
    return id;
  }

  String collection() {
    return collection;
  }

  ReindexRequest request() {
    return request;
  }

  synchronized void phase(String next) {
    Instant now = Instant.now();
    timings.merge(phase, Duration.between(phaseStarted, now).toMillis(), Long::sum);
    phase = next;
    phaseStarted = now;
    shards.clear();
  }

  void holdReadOnly(boolean held) {
    this.readOnlyHeld = held;
  }

  void installs(List<Map<String, Object>> pending) {
    this.installs = List.copyOf(pending);
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> installs(Map<String, Object> saved) {
    return (List<Map<String, Object>>) saved.getOrDefault(INSTALLS, List.of());
  }

  boolean readOnlyHeld() {
    return readOnlyHeld;
  }

  List<Map<String, Object>> dropped() {
    return dropped;
  }

  void dropped(List<Map<String, Object>> replicas) {
    this.dropped = List.copyOf(replicas);
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> dropped(Map<String, Object> saved) {
    return (List<Map<String, Object>>) saved.getOrDefault(DROPPED, List.of());
  }

  void shard(String shard, Map<String, Object> progress) {
    shards.put(shard, progress);
  }

  synchronized void finish(State state, Map<String, Object> result, String error) {
    Instant now = Instant.now();
    timings.merge(phase, Duration.between(phaseStarted, now).toMillis(), Long::sum);
    phaseStarted = now;
    this.state = state;
    this.result = Map.copyOf(result);
    this.error = error;
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("id", id);
    map.put("collection", collection);
    map.put("node", node);
    map.put(Wire.STATE, state.name());
    map.put(Wire.PHASE, phase);
    map.put("phaseMillis", new LinkedHashMap<>(timings));
    map.put("startedAt", started.toString());
    map.put("updatedAt", Instant.now().toString());
    map.put("request", request.toMap());
    map.put("shards", new LinkedHashMap<>(shards));
    map.put(Wire.RESULT, result);
    map.put(READ_ONLY_HELD, readOnlyHeld);
    map.put(INSTALLS, installs);
    map.put(DROPPED, dropped);
    if (error != null) {
      map.put(Wire.ERROR, error);
    }
    return map;
  }
}
