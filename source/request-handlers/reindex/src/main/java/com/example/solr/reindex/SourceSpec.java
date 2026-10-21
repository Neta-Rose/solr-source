package com.example.solr.reindex;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

record SourceSpec(
    Optional<String> zkHost,
    String collection,
    Optional<String> user,
    Optional<String> password,
    String handler) {

  boolean local() {
    return zkHost.isEmpty();
  }

  List<String> zkServers() {
    return zkHost.map(SourceSpec::hostsOf).orElse(List.of());
  }

  Optional<String> zkChroot() {
    return zkHost.flatMap(
        host -> {
          int slash = host.indexOf('/');
          return slash < 0 ? Optional.empty() : Optional.of(host.substring(slash));
        });
  }

  Optional<Credentials> credentials() {
    return user.map(name -> new Credentials(name, password.orElse("")));
  }

  SourceSpec connectionKey() {
    return new SourceSpec(zkHost, "", user, password, "");
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    zkHost.ifPresent(value -> map.put("zkHost", value));
    map.put("collection", collection);
    user.ifPresent(value -> map.put("user", value));
    map.put("handler", handler);
    return map;
  }

  private static List<String> hostsOf(String zkHost) {
    int slash = zkHost.indexOf('/');
    String hosts = slash < 0 ? zkHost : zkHost.substring(0, slash);
    return Arrays.stream(hosts.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
  }

  record Credentials(String user, String password) {}
}
