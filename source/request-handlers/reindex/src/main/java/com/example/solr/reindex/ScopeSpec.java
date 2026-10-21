package com.example.solr.reindex;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;

record ScopeSpec(
    String query,
    List<String> filters,
    Optional<String> range,
    Optional<String> routeField,
    long now) {

  ScopeSpec {
    filters = List.copyOf(filters);
  }

  ScopeSpec withFilter(String filter) {
    return new ScopeSpec(
        query, Stream.concat(filters.stream(), Stream.of(filter)).toList(), range, routeField, now);
  }

  ScopeSpec unrouted() {
    return new ScopeSpec(query, filters, Optional.empty(), Optional.empty(), now);
  }

  String key() {
    String canonical =
        String.join(
            "\u0000",
            Stream.of(
                    Stream.of(query),
                    filters.stream().sorted(),
                    Stream.of(range.orElse(""), routeField.orElse(""), Long.toString(now)))
                .flatMap(s -> s)
                .toList());
    return Hashing.sha256(canonical);
  }

  ModifiableSolrParams writeTo(ModifiableSolrParams params) {
    params.set(Wire.SCOPE_QUERY, query);
    filters.forEach(filter -> params.add(Wire.SCOPE_FILTER, filter));
    range.ifPresent(value -> params.set(Wire.SCOPE_RANGE, value));
    routeField.ifPresent(value -> params.set(Wire.SCOPE_ROUTE_FIELD, value));
    params.set(Wire.SCOPE_NOW, Long.toString(now));
    return params;
  }

  static ScopeSpec readFrom(SolrParams params) {
    return new ScopeSpec(
        params.get(Wire.SCOPE_QUERY, "*:*"),
        Optional.ofNullable(params.getParams(Wire.SCOPE_FILTER))
            .map(Arrays::asList)
            .orElse(List.of()),
        Optional.ofNullable(params.get(Wire.SCOPE_RANGE)),
        Optional.ofNullable(params.get(Wire.SCOPE_ROUTE_FIELD)),
        params.required().getLong(Wire.SCOPE_NOW));
  }

  SolrParams asQueryParams() {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(CommonParams.Q, query);
    params.set(CommonParams.NOW, Long.toString(now));
    filters.forEach(filter -> params.add(CommonParams.FQ, filter));
    return params;
  }
}
