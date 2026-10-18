package com.example.solr.clausestats;

import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrRequestInfo;

/** The per-request accumulator root, stored in the request context. */
final class ClauseStatsContext {

  private static final String KEY = ClauseStatsContext.class.getName();

  private final ClauseStatsParams params;
  private final boolean scoresObservable;
  private final Map<String, Queue<ClauseAccumulator>> clauses = new ConcurrentHashMap<>();
  private final Set<String> warnings = ConcurrentHashMap.newKeySet();

  ClauseStatsContext(ClauseStatsParams params, boolean scoresObservable) {
    this.params = params;
    this.scoresObservable = scoresObservable;
  }

  static Optional<ClauseStatsContext> current() {
    return Optional.ofNullable(SolrRequestInfo.getRequestInfo())
        .map(SolrRequestInfo::getReq)
        .flatMap(ClauseStatsContext::of);
  }

  static Optional<ClauseStatsContext> of(SolrQueryRequest req) {
    return Optional.ofNullable((ClauseStatsContext) req.getContext().get(KEY));
  }

  void installOn(SolrQueryRequest req) {
    req.getContext().put(KEY, this);
  }

  ClauseStatsParams params() {
    return params;
  }

  boolean selects(String tag) {
    return params.tags().selects(tag);
  }

  boolean scoresObservable() {
    return scoresObservable;
  }

  ClauseAccumulator register(String tag, CollectMode collect) {
    ClauseAccumulator clause = new ClauseAccumulator(collect);
    clauses.computeIfAbsent(tag, unused -> new ConcurrentLinkedQueue<>()).add(clause);
    return clause;
  }

  void warn(String code) {
    warnings.add(code);
  }

  ShardStats snapshot(long matchedDocs) {
    NavigableMap<String, TagTotals> tags = new TreeMap<>();
    clauses.forEach((tag, accumulators) -> tags.put(tag, totals(accumulators)));
    return new ShardStats(matchedDocs, params.exact(), tags, new TreeSet<>(warnings));
  }

  private static TagTotals totals(Queue<ClauseAccumulator> accumulators) {
    return accumulators.stream()
        .map(ClauseAccumulator::totals)
        .reduce(TagTotals::plus)
        .orElseThrow();
  }
}
