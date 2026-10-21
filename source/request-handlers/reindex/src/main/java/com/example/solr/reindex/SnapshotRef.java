package com.example.solr.reindex;

import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.solr.common.util.NamedList;

record SnapshotRef(
    CoreRef core, String id, long maxVersion, int segmentCount, boolean blocks, int createdMajor) {

  static SnapshotRef of(CoreRef core, NamedList<Object> pinned) {
    return new SnapshotRef(
        core,
        (String) pinned.get(Wire.SNAPSHOT),
        ((Number) pinned.get("maxVersion")).longValue(),
        ((Number) pinned.get("segmentCount")).intValue(),
        (Boolean) pinned.get("blocks"),
        ((Number) pinned.get("createdMajor")).intValue());
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("core", core.toMap());
    map.put("id", id);
    map.put("maxVersion", maxVersion);
    map.put("segmentCount", segmentCount);
    map.put("blocks", blocks);
    map.put("createdMajor", createdMajor);
    return map;
  }

  static SnapshotRef fromMap(Map<?, ?> map) {
    return new SnapshotRef(
        CoreRef.fromMap((Map<?, ?>) map.get("core")),
        Names.requireToken((String) map.get("id"), "snapshot id"),
        ((Number) map.get("maxVersion")).longValue(),
        ((Number) map.get("segmentCount")).intValue(),
        (Boolean) map.get("blocks"),
        ((Number) map.get("createdMajor")).intValue());
  }
}
