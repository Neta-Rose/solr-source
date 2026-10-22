package com.example.solr.reindex;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.params.UpdateParams;

record ReindexRequest(
    Mode mode,
    SourceSpec source,
    String query,
    List<String> filters,
    Optional<String> chain,
    boolean clean,
    boolean dryRun,
    boolean commitSource,
    int threads,
    int slices,
    int batchSize,
    Duration settle,
    Duration lease,
    List<String> skipFields,
    boolean allowLossy,
    Comparison comparison,
    boolean rebuildReplicas,
    long now) {

  static final String MODE = "mode";
  static final String SOURCE = "source";
  static final String SOURCE_ZK_HOST = "source.zkHost";
  static final String SOURCE_COLLECTION = "source.collection";
  static final String SOURCE_USER = "source.user";
  static final String SOURCE_PASSWORD = "source.password";
  static final String SOURCE_HANDLER = "source.handler";
  static final String CLEAN = "clean";
  static final String DRY_RUN = "dryRun";
  static final String COMMIT_SOURCE = "commitSource";
  static final String THREADS = "threads";
  static final String SLICES = "slices";
  static final String BATCH_SIZE = "batchSize";
  static final String SETTLE = "settleSeconds";
  static final String LEASE = "leaseSeconds";
  static final String SKIP_FIELDS = "skipFields";
  static final String ALLOW_LOSSY = "allowLossy";
  static final String NOW = "now";
  static final String REBUILD_REPLICAS = "rebuildReplicas";

  static final int AUTO = 0;

  private static final int MAX_THREADS = 256;
  private static final int DEFAULT_SLICES = 4;
  private static final int MAX_BATCH = 10_000;
  private static final Duration MAX_SETTLE = Duration.ofMinutes(10);
  static final Duration MIN_LEASE = Duration.ofSeconds(30);
  static final Duration MAX_LEASE = Duration.ofHours(6);

  ReindexRequest {
    Objects.requireNonNull(mode);
    Objects.requireNonNull(source);
    filters = List.copyOf(filters);
    skipFields = List.copyOf(skipFields);
    skipFields.forEach(field -> Names.requireToken(field, "skipped field"));
    require(
        threads >= AUTO && threads <= MAX_THREADS,
        THREADS + " must be in [1, " + MAX_THREADS + "]");
    require(slices > 0 && slices <= MAX_THREADS, SLICES + " must be in [1, " + MAX_THREADS + "]");
    require(
        batchSize > 0 && batchSize <= MAX_BATCH, BATCH_SIZE + " must be in [1, " + MAX_BATCH + "]");
    require(
        !settle.isNegative() && settle.compareTo(MAX_SETTLE) <= 0,
        SETTLE + " must be in [0, " + MAX_SETTLE.toSeconds() + "]");
    require(
        lease.compareTo(MIN_LEASE) >= 0 && lease.compareTo(MAX_LEASE) <= 0,
        LEASE + " must be in [" + MIN_LEASE.toSeconds() + ", " + MAX_LEASE.toSeconds() + "]");
    Objects.requireNonNull(comparison);
    require(mode != Mode.MIRROR || !dryRun, "dryRun does not apply to mirror");
  }

  static ReindexRequest parse(
      SolrParams params, String handlerPath, String targetCollection, SourceRegistry sources) {
    require(
        params.get(SOURCE_USER) == null && params.get(SOURCE_PASSWORD) == null,
        "Source credentials belong in the handler configuration of a named source");
    int threads = params.getInt(THREADS, AUTO);
    require(
        params.get(THREADS) == null || threads > AUTO,
        THREADS + " must be in [1, " + MAX_THREADS + "]");
    SourceSpec source =
        sources.resolve(
            Optional.ofNullable(params.get(SOURCE)).filter(s -> !s.isBlank()),
            Optional.ofNullable(params.get(SOURCE_ZK_HOST)).filter(s -> !s.isBlank()),
            Optional.ofNullable(params.get(SOURCE_COLLECTION)).orElse(targetCollection),
            params.get(SOURCE_HANDLER, handlerPath));
    ReindexRequest request =
        new ReindexRequest(
            Mode.parse(params.get(MODE, Mode.REPROCESS.wireName())),
            source,
            params.get(CommonParams.Q, "*:*"),
            Optional.ofNullable(params.getParams(CommonParams.FQ))
                .map(Arrays::asList)
                .orElse(List.of()),
            Optional.ofNullable(params.get(UpdateParams.UPDATE_CHAIN)),
            params.getBool(CLEAN, false),
            params.getBool(DRY_RUN, false),
            params.getBool(COMMIT_SOURCE, true),
            threads,
            params.getInt(SLICES, threads == AUTO ? DEFAULT_SLICES : threads),
            params.getInt(BATCH_SIZE, 500),
            Duration.ofSeconds(params.getLong(SETTLE, 5)),
            Duration.ofSeconds(params.getLong(LEASE, 600)),
            Optional.ofNullable(params.getParams(SKIP_FIELDS)).stream()
                .flatMap(Arrays::stream)
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList(),
            params.getBool(ALLOW_LOSSY, false),
            Comparison.parse(params),
            params.getBool(REBUILD_REPLICAS, false),
            System.currentTimeMillis());
    require(
        !(request.inPlace(targetCollection) && request.mode != Mode.REPROCESS),
        request.mode.wireName() + " needs a source other than the target collection");
    require(
        !(request.inPlace(targetCollection) && request.clean),
        "clean does not apply when a collection is reprocessed in place");
    return request;
  }

  @SuppressWarnings("unchecked")
  static ReindexRequest fromMap(Map<String, Object> map, SourceRegistry sources) {
    @SuppressWarnings("unchecked")
    Map<String, Object> source = (Map<String, Object>) map.get("source");
    @SuppressWarnings("unchecked")
    List<String> filters = (List<String>) map.getOrDefault("filters", List.of());
    return new ReindexRequest(
        Mode.parse((String) map.get(MODE)),
        sources.resolve(
            Optional.ofNullable((String) source.get("name")),
            Optional.ofNullable((String) source.get("zkHost")),
            (String) source.get("collection"),
            (String) source.get("handler")),
        (String) map.get("query"),
        filters,
        Optional.ofNullable((String) map.get("chain")),
        (Boolean) map.get(CLEAN),
        (Boolean) map.get(DRY_RUN),
        (Boolean) map.get(COMMIT_SOURCE),
        number(map, THREADS).intValue(),
        number(map, SLICES).intValue(),
        number(map, BATCH_SIZE).intValue(),
        Duration.ofSeconds(number(map, SETTLE).longValue()),
        Duration.ofSeconds(number(map, LEASE).longValue()),
        strings(map, SKIP_FIELDS),
        (Boolean) map.get(ALLOW_LOSSY),
        Comparison.fromMap((Map<String, Object>) map.get("comparison")),
        (Boolean) map.get(REBUILD_REPLICAS),
        number(map, NOW).longValue());
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(MODE, mode.wireName());
    map.put("source", source.toMap());
    map.put("query", query);
    map.put("filters", filters);
    chain.ifPresent(value -> map.put("chain", value));
    map.put(CLEAN, clean);
    map.put(DRY_RUN, dryRun);
    map.put(COMMIT_SOURCE, commitSource);
    map.put(THREADS, threads);
    map.put(SLICES, slices);
    map.put(BATCH_SIZE, batchSize);
    map.put(SETTLE, settle.toSeconds());
    map.put(LEASE, lease.toSeconds());
    map.put(SKIP_FIELDS, skipFields);
    map.put(ALLOW_LOSSY, allowLossy);
    map.put("comparison", comparison.toMap());
    map.put(REBUILD_REPLICAS, rebuildReplicas);
    map.put(NOW, now);
    return map;
  }

  boolean inPlace(String targetCollection) {
    return source.local() && source.collection().equals(targetCollection);
  }

  int threadsOr(int automatic) {
    return threads == AUTO ? automatic : threads;
  }

  ScopeSpec scope(Optional<String> range, Optional<String> routeField) {
    return new ScopeSpec(query, filters, range, routeField, now);
  }

  ReindexRequest withSource(SourceSpec replacement) {
    return new ReindexRequest(
        mode,
        replacement,
        query,
        filters,
        chain,
        clean,
        dryRun,
        commitSource,
        threads,
        slices,
        batchSize,
        settle,
        lease,
        skipFields,
        allowLossy,
        comparison,
        rebuildReplicas,
        now);
  }

  @SuppressWarnings("unchecked")
  private static List<String> strings(Map<String, Object> map, String key) {
    return (List<String>) map.getOrDefault(key, List.of());
  }

  private static Number number(Map<String, Object> map, String key) {
    return (Number) map.get(key);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new SolrException(ErrorCode.BAD_REQUEST, message);
    }
  }
}
