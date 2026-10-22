package com.example.solr.reindex;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.ClusterState;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.util.Utils;

record PhaseSpec(
    String job,
    Phase phase,
    ReindexRequest request,
    boolean inPlace,
    List<Plan.SourcePart> parts,
    Optional<String> routeField,
    Map<String, SnapshotRef> before,
    Map<String, SnapshotRef> after,
    Reconcile.Marks marks,
    Optional<String> baseline,
    Optional<MirrorStep> mirror) {

  enum Phase {
    MARK(false),
    COPY(false),
    CONVERGE(false),
    VERIFY(false),
    DIFF(false),
    REPAIR(false),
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

  record MirrorStep(long clockFloor, Optional<Built> built) {

    static MirrorStep planned(long clockFloor) {
      return new MirrorStep(clockFloor, Optional.empty());
    }

    MirrorStep withBuild(String previous, String name, long documents) {
      return new MirrorStep(clockFloor, Optional.of(new Built(previous, name, documents)));
    }

    Built requireBuilt() {
      return built.orElseThrow(
          () -> new SolrException(ErrorCode.BAD_REQUEST, "No mirror build to act on"));
    }

    Map<String, Object> toMap() {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("clockFloor", clockFloor);
      built.ifPresent(
          b -> {
            map.put("previous", b.previous());
            map.put("built", b.name());
            map.put("documents", b.documents());
          });
      return map;
    }

    static MirrorStep fromMap(Map<?, ?> map) {
      long clockFloor = ((Number) map.get("clockFloor")).longValue();
      Optional<Built> built =
          Optional.ofNullable((String) map.get("built"))
              .map(
                  name ->
                      new Built(
                          (String) map.get("previous"),
                          name,
                          ((Number) map.get("documents")).longValue()));
      return new MirrorStep(clockFloor, built);
    }
  }

  record Built(String previous, String name, long documents) {

    Built {
      Names.requireIndexDirectory(previous);
      Names.requireBuildDirectory(name);
    }

    String installed() {
      return Names.installedName(name);
    }
  }

  PhaseSpec {
    Names.requireToken(job, "job id");
    parts.forEach(part -> Names.requireToken(part.slice(), "source shard"));
    baseline.ifPresent(id -> Names.requireToken(id, "baseline snapshot"));
    parts = List.copyOf(parts);
    before = Map.copyOf(before);
    after = Map.copyOf(after);
  }

  static PhaseSpec of(
      String job,
      Phase phase,
      ReindexRequest request,
      boolean inPlace,
      Plan.TargetShard shard,
      Plan plan) {
    return new PhaseSpec(
        job,
        phase,
        request,
        inPlace,
        shard.parts(),
        plan.routeField(),
        Map.of(),
        Map.of(),
        new Reconcile.Marks(0, request.clean()),
        Optional.empty(),
        Optional.empty());
  }

  static PhaseSpec forMirrorStep(String job, Phase phase, ReindexRequest request, MirrorStep step) {
    return new PhaseSpec(
        job,
        phase,
        request,
        false,
        List.of(),
        Optional.empty(),
        Map.of(),
        Map.of(),
        new Reconcile.Marks(0, request.clean()),
        Optional.empty(),
        Optional.of(step));
  }

  PhaseSpec with(Phase next) {
    return new PhaseSpec(
        job, next, request, inPlace, parts, routeField, before, after, marks, baseline, mirror);
  }

  PhaseSpec withSnapshots(Map<String, SnapshotRef> nextBefore, Map<String, SnapshotRef> nextAfter) {
    return new PhaseSpec(
        job,
        phase,
        request,
        inPlace,
        parts,
        routeField,
        nextBefore,
        nextAfter,
        marks,
        baseline,
        mirror);
  }

  PhaseSpec withMarks(Reconcile.Marks nextMarks, Optional<String> nextBaseline) {
    return new PhaseSpec(
        job,
        phase,
        request,
        inPlace,
        parts,
        routeField,
        before,
        after,
        nextMarks,
        nextBaseline,
        mirror);
  }

  PhaseSpec withMirror(MirrorStep step) {
    return new PhaseSpec(
        job,
        phase,
        request,
        inPlace,
        parts,
        routeField,
        before,
        after,
        marks,
        baseline,
        Optional.of(step));
  }

  MirrorStep mirrorStep() {
    return mirror.orElseThrow(
        () -> new SolrException(ErrorCode.BAD_REQUEST, phase + " needs a mirror step"));
  }

  ScopeSpec scope(Plan.SourcePart part) {
    return request.scope(part.filterRange(), routeField);
  }

  void requireKnownSources(ClusterState sourceState) {
    DocCollection collection = sourceState.getCollectionOrNull(request.source().collection());
    if (collection == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Unknown source collection");
    }
    Stream.concat(before.values().stream(), after.values().stream())
        .map(SnapshotRef::core)
        .forEach(
            core -> {
              boolean known =
                  collection.getReplicasOnNode(core.node()).stream()
                      .anyMatch(
                          replica ->
                              replica.getCoreName().equals(core.core())
                                  && replica.getBaseUrl().equals(core.baseUrl()));
              if (!known) {
                throw new SolrException(
                    ErrorCode.BAD_REQUEST,
                    "Snapshot core " + core.core() + " is not part of the source collection");
              }
            });
  }

  String toJson() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("job", job);
    map.put("phase", phase.name());
    map.put("request", request.toMap());
    map.put("inPlace", inPlace);
    map.put("parts", parts.stream().map(Plan.SourcePart::toMap).toList());
    routeField.ifPresent(field -> map.put("routeField", field));
    map.put("before", encode(before));
    map.put("after", encode(after));
    map.put("copyMark", marks.copy());
    baseline.ifPresent(value -> map.put("baseline", value));
    mirror.ifPresent(step -> map.put("mirror", step.toMap()));
    return Utils.toJSONString(map);
  }

  @SuppressWarnings("unchecked")
  static PhaseSpec fromJson(String json, SourceRegistry sources) {
    Map<String, Object> map = (Map<String, Object>) Utils.fromJSONString(json);
    ReindexRequest request =
        ReindexRequest.fromMap((Map<String, Object>) map.get("request"), sources);
    return new PhaseSpec(
        (String) map.get("job"),
        Phase.valueOf((String) map.get("phase")),
        request,
        (Boolean) map.get("inPlace"),
        ((List<Map<String, Object>>) map.get("parts"))
            .stream().map(Plan.SourcePart::fromMap).toList(),
        Optional.ofNullable((String) map.get("routeField")),
        decode((Map<String, Map<String, Object>>) map.get("before")),
        decode((Map<String, Map<String, Object>>) map.get("after")),
        new Reconcile.Marks(number(map, "copyMark"), request.clean()),
        Optional.ofNullable((String) map.get("baseline")),
        Optional.ofNullable((Map<?, ?>) map.get("mirror")).map(MirrorStep::fromMap));
  }

  private static long number(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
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
