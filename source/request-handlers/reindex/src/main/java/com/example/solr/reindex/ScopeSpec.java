package com.example.solr.reindex;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;

record ScopeSpec(
    String query, List<String> filters, Optional<String> range, Optional<String> routeField) {

  ScopeSpec {
    filters = List.copyOf(filters);
  }

  ScopeSpec withFilter(String filter) {
    return new ScopeSpec(
        query, Stream.concat(filters.stream(), Stream.of(filter)).toList(), range, routeField);
  }

  ScopeSpec unrouted() {
    return new ScopeSpec(query, filters, Optional.empty(), Optional.empty());
  }

  String key() {
    String canonical =
        String.join(
            "\u0000",
            Stream.of(
                    Stream.of(query),
                    filters.stream().sorted(),
                    Stream.of(range.orElse(""), routeField.orElse("")))
                .flatMap(s -> s)
                .toList());
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  ModifiableSolrParams writeTo(ModifiableSolrParams params) {
    params.set(Wire.SCOPE_QUERY, query);
    filters.forEach(filter -> params.add(Wire.SCOPE_FILTER, filter));
    range.ifPresent(value -> params.set(Wire.SCOPE_RANGE, value));
    routeField.ifPresent(value -> params.set(Wire.SCOPE_ROUTE_FIELD, value));
    return params;
  }

  static ScopeSpec readFrom(SolrParams params) {
    return new ScopeSpec(
        params.get(Wire.SCOPE_QUERY, "*:*"),
        Optional.ofNullable(params.getParams(Wire.SCOPE_FILTER))
            .map(Arrays::asList)
            .orElse(List.of()),
        Optional.ofNullable(params.get(Wire.SCOPE_RANGE)),
        Optional.ofNullable(params.get(Wire.SCOPE_ROUTE_FIELD)));
  }

  SolrParams asQueryParams() {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(CommonParams.Q, query);
    filters.forEach(filter -> params.add(CommonParams.FQ, filter));
    return params;
  }
}
