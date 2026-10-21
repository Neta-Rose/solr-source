package com.example.solr.reindex;

import java.util.Map;
import org.apache.solr.common.cloud.Replica;

record CoreRef(String baseUrl, String core, String node) {

  static CoreRef of(Replica replica) {
    return new CoreRef(replica.getBaseUrl(), replica.getCoreName(), replica.getNodeName());
  }

  Map<String, Object> toMap() {
    return Map.of("baseUrl", baseUrl, "core", core, "node", node);
  }

  static CoreRef fromMap(Map<?, ?> map) {
    return new CoreRef(
        (String) map.get("baseUrl"), (String) map.get("core"), (String) map.get("node"));
  }
}
