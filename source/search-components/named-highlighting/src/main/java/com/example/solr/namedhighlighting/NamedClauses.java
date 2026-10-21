package com.example.solr.namedhighlighting;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import org.apache.lucene.search.Query;
import org.apache.solr.request.SolrQueryRequest;

/**
 * The {@code {!named}} clauses parsed for one request in {@link NamedHighlightMode#NAMES} mode,
 * kept here instead of wrapping them so that the searched query is exactly the unnamed one. Parsing
 * is single-threaded within a request; a clause parsed twice is kept once.
 */
final class NamedClauses {

  private static final String KEY = NamedClauses.class.getName();

  private final SortedMap<String, Set<Query>> byName = new TreeMap<>();

  static NamedClauses of(SolrQueryRequest req) {
    return (NamedClauses) req.getContext().computeIfAbsent(KEY, unused -> new NamedClauses());
  }

  void add(String name, Query query) {
    byName.computeIfAbsent(name, unused -> new LinkedHashSet<>()).add(query);
  }

  /** Every name with its clauses, in name order. */
  SortedMap<String, Set<Query>> byName() {
    return byName;
  }
}
