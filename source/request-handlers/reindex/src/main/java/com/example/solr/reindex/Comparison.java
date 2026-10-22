package com.example.solr.reindex;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;

record Comparison(List<String> fields, List<String> ignored, List<String> newer) {

  static final String FIELDS = "compare.fields";
  static final String IGNORED = "compare.ignore";
  static final String NEWER = "compare.newer";

  Comparison {
    fields = List.copyOf(fields);
    ignored = List.copyOf(ignored);
    newer = List.copyOf(newer);
    fields.forEach(field -> Names.requireToken(field, "compared field"));
    ignored.forEach(field -> Names.requireToken(field, "ignored field"));
  }

  static Comparison parse(SolrParams params) {
    return new Comparison(
        tokens(params, FIELDS),
        tokens(params, IGNORED),
        Optional.ofNullable(params.getParams(NEWER)).map(Arrays::asList).orElse(List.of()));
  }

  boolean compares(String field) {
    return (fields.isEmpty() || fields.contains(field)) && !ignored.contains(field);
  }

  Predicate<String> comparing(List<String> skipped) {
    return field -> compares(field) && !skipped.contains(field);
  }

  ModifiableSolrParams writeTo(ModifiableSolrParams params) {
    params.set(FIELDS, String.join(",", fields));
    params.set(IGNORED, String.join(",", ignored));
    newer.forEach(expression -> params.add(NEWER, expression));
    return params;
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("fields", fields);
    map.put("ignored", ignored);
    map.put("newer", newer);
    return map;
  }

  @SuppressWarnings("unchecked")
  static Comparison fromMap(Map<String, Object> map) {
    return new Comparison(
        (List<String>) map.get("fields"),
        (List<String>) map.get("ignored"),
        (List<String>) map.get("newer"));
  }

  private static List<String> tokens(SolrParams params, String name) {
    return Optional.ofNullable(params.getParams(name)).stream()
        .flatMap(Arrays::stream)
        .flatMap(value -> Arrays.stream(value.split(",")))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .toList();
  }
}
