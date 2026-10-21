package com.example.solr.reindex;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.Utils;

record PhaseSpec(
    String job,
    Phase phase,
    ReindexRequest request,
    List<Plan.SourcePart> parts,
    Optional<String> routeField,
    Map<String, SnapshotRef> before,
    Map<String, SnapshotRef> after,
    Reconcile.Marks marks,
    Optional<String> index,
    long expected) {

  enum Phase {
    MARK(false),
    COPY(false),
    CATCH_UP(false),
    SWEEP(false),
    VERIFY(false),
    DIFF(false),
    MIRROR_BUILD(true),
    MIRROR_INSTALL(true),
    MIRROR_ROLLBACK(true),
    MIRROR_COMMIT(true);

    private final boolean mirror;

    Phase(boolean mirror) {
      this.mirror = mirror;
    }

    boolean mirror() {
      return mirror;
    }
  }

  PhaseSpec {
    parts = List.copyOf(parts);
    before = Map.copyOf(before);
    after = Map.copyOf(after);
  }

  static PhaseSpec of(
      String job, Phase phase, ReindexRequest request, Plan.TargetShard shard, Plan plan) {
    return new PhaseSpec(
        job,
        phase,
        request,
        shard.parts(),
        plan.routeField(),
        Map.of(),
        Map.of(),
        new Reconcile.Marks(0, 0, request.clean()),
        Optional.empty(),
        0);
  }

  PhaseSpec with(Phase next) {
    return new PhaseSpec(
        job, next, request, parts, routeField, before, after, marks, index, expected);
  }

  PhaseSpec withSnapshots(Map<String, SnapshotRef> before, Map<String, SnapshotRef> after) {
    return new PhaseSpec(
        job, phase, request, parts, routeField, before, after, marks, index, expected);
  }

  PhaseSpec withMarks(Reconcile.Marks marks) {
    return new PhaseSpec(
        job, phase, request, parts, routeField, before, after, marks, index, expected);
  }

  PhaseSpec withIndex(String index, long expected) {
    return new PhaseSpec(
        job, phase, request, parts, routeField, before, after, marks, Optional.of(index), expected);
  }

  ScopeSpec scope(Plan.SourcePart part) {
    return request.scope(part.filterRange(), routeField);
  }

  String toJson() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("job", job);
    map.put("phase", phase.name());
    map.put("request", request.toMap());
    map.put("parts", parts.stream().map(Plan.SourcePart::toMap).toList());
    routeField.ifPresent(field -> map.put("routeField", field));
    map.put("before", encode(before));
    map.put("after", encode(after));
    map.put("copyMark", marks.copy());
    map.put("convergeMark", marks.converge());
    index.ifPresent(value -> map.put("index", value));
    map.put("expected", expected);
    return Utils.toJSONString(map);
  }

  @SuppressWarnings("unchecked")
  static PhaseSpec fromJson(String json, SolrParams localDefaults) {
    Map<String, Object> map = (Map<String, Object>) Utils.fromJSONString(json);
    ReindexRequest request =
        ReindexRequest.fromMap((Map<String, Object>) map.get("request"), localDefaults);
    return new PhaseSpec(
        (String) map.get("job"),
        Phase.valueOf((String) map.get("phase")),
        request,
        ((List<Map<String, Object>>) map.get("parts"))
            .stream().map(Plan.SourcePart::fromMap).toList(),
        Optional.ofNullable((String) map.get("routeField")),
        decode((Map<String, Map<String, Object>>) map.get("before")),
        decode((Map<String, Map<String, Object>>) map.get("after")),
        new Reconcile.Marks(
            ((Number) map.get("copyMark")).longValue(),
            ((Number) map.get("convergeMark")).longValue(),
            request.clean()),
        Optional.ofNullable((String) map.get("index")),
        ((Number) map.get("expected")).longValue());
  }

  private static Map<String, Object> encode(Map<String, SnapshotRef> refs) {
    return refs.entrySet().stream()
        .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().toMap()));
  }

  private static Map<String, SnapshotRef> decode(Map<String, Map<String, Object>> maps) {
    return maps.entrySet().stream()
        .collect(Collectors.toMap(Map.Entry::getKey, e -> SnapshotRef.fromMap(e.getValue())));
  }
}
