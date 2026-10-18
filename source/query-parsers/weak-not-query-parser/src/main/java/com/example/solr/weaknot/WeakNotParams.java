package com.example.solr.weaknot;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.search.QueryParsing;
import org.apache.solr.search.SyntaxError;

record WeakNotParams(
    String field, String include, List<String> excludes, int slop, int before, int after) {

  static final String NOT = "not";
  static final String SLOP = "slop";
  static final String BEFORE = "before";
  static final String AFTER = "after";

  static WeakNotParams parse(String qstr, SolrParams localParams, SolrParams params)
      throws SyntaxError {
    SolrParams local = localParams == null ? SolrParams.of() : localParams;
    String field = local.get(QueryParsing.F, params.get(CommonParams.DF));
    if (field == null) {
      throw new SyntaxError("weakNot: no field given (use f=<field> or df=<field>)");
    }
    if (qstr == null || qstr.isBlank()) {
      throw new SyntaxError("weakNot: no query text given (use v=... or trailing text)");
    }
    List<String> excludes =
        Optional.ofNullable(local.getParams(NOT)).stream()
            .flatMap(Arrays::stream)
            .filter(phrase -> !phrase.isBlank())
            .toList();
    return new WeakNotParams(
        field,
        qstr,
        excludes,
        nonNegative(local, SLOP),
        nonNegative(local, BEFORE),
        nonNegative(local, AFTER));
  }

  private static int nonNegative(SolrParams local, String name) throws SyntaxError {
    int value = local.getInt(name, 0);
    if (value < 0) {
      throw new SyntaxError("weakNot: " + name + " must be >= 0, got " + value);
    }
    return value;
  }
}
