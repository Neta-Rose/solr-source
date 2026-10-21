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
    Duration lease) {

  static final String MODE = "mode";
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

  private static final int MAX_THREADS = 1024;
  private static final int MAX_BATCH = 100_000;

  ReindexRequest {
    Objects.requireNonNull(mode);
    Objects.requireNonNull(source);
    filters = List.copyOf(filters);
    require(
        threads > 0 && threads <= MAX_THREADS, THREADS + " must be in [1, " + MAX_THREADS + "]");
    require(slices > 0 && slices <= MAX_THREADS, SLICES + " must be in [1, " + MAX_THREADS + "]");
    require(
        batchSize > 0 && batchSize <= MAX_BATCH, BATCH_SIZE + " must be in [1, " + MAX_BATCH + "]");
    require(!settle.isNegative(), SETTLE + " must not be negative");
    require(lease.toSeconds() >= 30, LEASE + " must be at least 30");
    require(
        mode != Mode.MIRROR || !dryRun, "dryRun compares documents and applies to reprocess only");
  }

  static ReindexRequest parse(SolrParams params, String handlerPath, String targetCollection) {
    int threads = params.getInt(THREADS, Runtime.getRuntime().availableProcessors());
    SourceSpec source =
        new SourceSpec(
            Optional.ofNullable(params.get(SOURCE_ZK_HOST)).filter(s -> !s.isBlank()),
            Optional.ofNullable(params.get(SOURCE_COLLECTION)).orElse(targetCollection),
            Optional.ofNullable(params.get(SOURCE_USER)),
            Optional.ofNullable(params.get(SOURCE_PASSWORD)),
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
            params.getInt(SLICES, threads),
            params.getInt(BATCH_SIZE, 1000),
            Duration.ofSeconds(params.getLong(SETTLE, 5)),
            Duration.ofSeconds(params.getLong(LEASE, 600)));
    require(
        !(request.inPlace(targetCollection) && request.mode == Mode.MIRROR),
        "mirror needs a source other than the target collection");
    return request;
  }

  static ReindexRequest fromMap(Map<String, Object> map, SolrParams localDefaults) {
    @SuppressWarnings("unchecked")
    Map<String, Object> source = (Map<String, Object>) map.get("source");
    @SuppressWarnings("unchecked")
    List<String> filters = (List<String>) map.getOrDefault("filters", List.of());
    return new ReindexRequest(
        Mode.parse((String) map.get(MODE)),
        new SourceSpec(
            Optional.ofNullable((String) source.get("zkHost")),
            (String) source.get("collection"),
            Optional.ofNullable((String) source.get("user")),
            Optional.ofNullable(localDefaults.get(SOURCE_PASSWORD)),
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
        Duration.ofSeconds(number(map, LEASE).longValue()));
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
    return map;
  }

  boolean inPlace(String targetCollection) {
    return source.local() && source.collection().equals(targetCollection);
  }

  ScopeSpec scope(Optional<String> range, Optional<String> routeField) {
    return new ScopeSpec(query, filters, range, routeField);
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
