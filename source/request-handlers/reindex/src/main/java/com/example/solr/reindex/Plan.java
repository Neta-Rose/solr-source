package com.example.solr.reindex;

import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.ClusterState;
import org.apache.solr.common.cloud.CompositeIdRouter;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.DocRouter;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.cloud.Slice;

record Plan(Map<String, CoreRef> sources, List<TargetShard> targets, Optional<String> routeField) {

  record SourcePart(String slice, Optional<String> filterRange) {

    Map<String, Object> toMap() {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("slice", slice);
      filterRange.ifPresent(range -> map.put("range", range));
      return map;
    }

    static SourcePart fromMap(Map<?, ?> map) {
      return new SourcePart(
          (String) map.get("slice"), Optional.ofNullable((String) map.get("range")));
    }
  }

  record TargetShard(
      String slice, CoreRef leader, List<CoreRef> replicas, List<SourcePart> parts) {}

  static Plan of(
      ClusterState sourceState,
      String sourceCollection,
      ClusterState targetState,
      String targetCollection,
      String salt) {
    DocCollection source = collection(sourceState, sourceCollection);
    DocCollection target = collection(targetState, targetCollection);
    if (!(target.getRouter() instanceof CompositeIdRouter)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "Target collection must use the compositeId router");
    }
    Set<String> sourceLive = sourceState.getLiveNodes();
    Set<String> targetLive = targetState.getLiveNodes();
    Map<String, CoreRef> sources = new LinkedHashMap<>();
    source.getActiveSlices().stream()
        .sorted(Comparator.comparing(Slice::getName))
        .forEach(slice -> sources.put(slice.getName(), pick(slice, sourceLive, salt)));
    List<TargetShard> targets =
        target.getActiveSlices().stream()
            .sorted(Comparator.comparing(Slice::getName))
            .map(slice -> targetShard(slice, source.getActiveSlices(), targetLive))
            .toList();
    return new Plan(
        sources, targets, Optional.ofNullable(target.getRouter().getRouteField(target)));
  }

  private static TargetShard targetShard(
      Slice slice, Collection<Slice> sourceSlices, Set<String> live) {
    DocRouter.Range range = slice.getRange();
    if (range == null) {
      throw new SolrException(
          ErrorCode.SERVER_ERROR, "Target shard " + slice.getName() + " has no hash range");
    }
    Replica leader = slice.getLeader();
    if (leader == null || !leader.isActive(live)) {
      throw new SolrException(
          ErrorCode.SERVICE_UNAVAILABLE,
          "Target shard " + slice.getName() + " has no active leader");
    }
    List<CoreRef> replicas =
        slice.getReplicas(replica -> replica.isActive(live)).stream()
            .sorted(Comparator.comparing(Replica::getCoreName))
            .map(CoreRef::of)
            .toList();
    List<SourcePart> parts =
        sourceSlices.stream()
            .sorted(Comparator.comparing(Slice::getName))
            .filter(s -> s.getRange() == null || s.getRange().overlaps(range))
            .map(
                s ->
                    new SourcePart(
                        s.getName(),
                        s.getRange() != null && s.getRange().isSubsetOf(range)
                            ? Optional.empty()
                            : Optional.of(range.toString())))
            .toList();
    return new TargetShard(slice.getName(), CoreRef.of(leader), replicas, parts);
  }

  private static CoreRef pick(Slice slice, Set<String> live, String salt) {
    List<Replica> candidates =
        slice.getReplicas(replica -> replica.isActive(live)).stream()
            .sorted(Comparator.comparing(Replica::getCoreName))
            .toList();
    if (candidates.isEmpty()) {
      throw new SolrException(
          ErrorCode.SERVICE_UNAVAILABLE,
          "Source shard " + slice.getName() + " has no active replica");
    }
    return CoreRef.of(
        candidates.get(Math.floorMod((salt + slice.getName()).hashCode(), candidates.size())));
  }

  private static DocCollection collection(ClusterState state, String name) {
    DocCollection collection = state.getCollectionOrNull(name, true);
    if (collection == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Collection " + name + " does not exist");
    }
    return collection;
  }
}
