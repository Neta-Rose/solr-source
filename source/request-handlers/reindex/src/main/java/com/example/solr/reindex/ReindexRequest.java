package com.example.solr.reindex;

import com.example.solr.reindex.cluster.Clusters.Source;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.params.UpdateParams;

/** A job's parameters. The raw params are kept, so they also serve as its stored and wire form. */
public record ReindexRequest(SolrParams params) {

  public enum Mode {
    MIRROR,
    REPROCESS,
    REPAIR
  }

  public static ReindexRequest of(SolrParams params) {
    ReindexRequest request = new ReindexRequest(params);
    request.mode();
    require(request.batchSize() > 0 && request.batchSize() <= 100_000, "batchSize out of range");
    require(request.writers() > 0 && request.writers() <= 64, "writers out of range");
    require(
        request.mode() == Mode.REPAIR || (request.newer().isEmpty() && request.ignored().isEmpty()),
        "compare.* applies to repair only");
    return request;
  }

  public static ReindexRequest fromMap(Map<String, Object> map) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    map.forEach((name, values) -> ((List<?>) values).forEach(v -> params.add(name, (String) v)));
    return of(params);
  }

  public Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    params.forEach(entry -> map.put(entry.getKey(), List.of(entry.getValue())));
    return map;
  }

  public Mode mode() {
    try {
      return Mode.valueOf(params.get("mode", "reprocess").toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "mode must be mirror, reprocess or repair");
    }
  }

  public Source source(Map<String, Source> configured, boolean allowAdHoc) {
    Optional<String> zkHost = Optional.ofNullable(params.get("source.zkHost"));
    return Optional.ofNullable(params.get("source"))
        .map(
            name ->
                Optional.ofNullable(configured.get(name))
                    .orElseThrow(
                        () -> new SolrException(ErrorCode.BAD_REQUEST, "Unknown source " + name)))
        .or(
            () -> {
              require(zkHost.isEmpty() || allowAdHoc, "Ad hoc source.zkHost is not allowed");
              return zkHost.map(host -> new Source(Optional.of(host), Optional.empty()));
            })
        .orElse(Source.LOCAL);
  }

  public String sourceCollection(String target) {
    return params.get("source.collection", target);
  }

  public String query() {
    return params.get(CommonParams.Q, "*:*");
  }

  public List<String> filters() {
    return values(CommonParams.FQ);
  }

  public boolean scoped() {
    return !"*:*".equals(query()) || !filters().isEmpty();
  }

  public List<String> ignored() {
    return values("compare.ignore");
  }

  public List<String> newer() {
    return values("compare.newer");
  }

  public Optional<String> chain() {
    return Optional.ofNullable(params.get(UpdateParams.UPDATE_CHAIN));
  }

  public int batchSize() {
    return params.getInt("batchSize", 1000);
  }

  public int writers() {
    return params.getInt("writers", 4);
  }

  public boolean dryRun() {
    return params.getBool("dryRun", false);
  }

  public boolean rebuildReplicas() {
    return params.getBool("rebuildReplicas", false);
  }

  public boolean allowLossy() {
    return params.getBool("allowLossy", false);
  }

  public boolean resume() {
    return params.getBool("resume", false);
  }

  private List<String> values(String name) {
    return Optional.ofNullable(params.getParams(name)).map(Arrays::asList).orElse(List.of());
  }

  static void require(boolean condition, String message) {
    if (!condition) {
      throw new SolrException(ErrorCode.BAD_REQUEST, message);
    }
  }
}
