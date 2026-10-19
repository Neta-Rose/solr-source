package com.example.solr.clausestats;

import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrRequestInfo;

/**
 * The per-request accumulator root, stored in the request context. Each clause is instrumented by
 * the first scoring execution while instrumenting is on; later executions (second passes, grouping,
 * expand, explain) see the plain inner weight.
 */
final class ClauseStatsContext {

  private static final String KEY = ClauseStatsContext.class.getName();

  private final ClauseStatsParams params;
  private final Optional<String> unsupportedReason;
  private final Map<TapQuery, ClauseAccumulator> instrumented = new ConcurrentHashMap<>();
  private final Set<TapQuery> unscored = ConcurrentHashMap.newKeySet();
  private final Set<String> warnings = ConcurrentHashMap.newKeySet();
  private final AtomicLong matched = new AtomicLong(-1);
  private volatile boolean instrumenting;

  ClauseStatsContext(
      ClauseStatsParams params, Optional<String> unsupportedReason, boolean instrumenting) {
    this.params = params;
    this.unsupportedReason = unsupportedReason;
    this.instrumenting = instrumenting;
    unsupportedReason.map(Warnings::unsupportedRequest).ifPresent(warnings::add);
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

  boolean observes(TapQuery clause) {
    return unsupportedReason.isEmpty() && params.tags().selects(clause.tag());
  }

  void startInstrumenting() {
    instrumenting = true;
  }

  boolean needsStatsPass() {
    return params.exact() && unsupportedReason.isEmpty() && matched().isEmpty();
  }

  Optional<ClauseAccumulator> instrument(TapQuery clause, CollectMode collect) {
    if (!instrumenting) {
      return Optional.empty();
    }
    ClauseAccumulator fresh = new ClauseAccumulator(collect);
    return instrumented.putIfAbsent(clause, fresh) == null ? Optional.of(fresh) : Optional.empty();
  }

  void unscored(TapQuery clause) {
    unscored.add(clause);
  }

  void matched(long count) {
    matched.compareAndSet(-1, count);
  }

  OptionalLong matched() {
    long count = matched.get();
    return count < 0 ? OptionalLong.empty() : OptionalLong.of(count);
  }

  void warn(String code) {
    warnings.add(code);
  }

  ShardStats snapshot(long matchedDocs) {
    NavigableMap<String, TagTotals> tags = new TreeMap<>();
    instrumented.forEach(
        (clause, accumulator) -> tags.merge(clause.tag(), accumulator.totals(), TagTotals::plus));
    NavigableSet<String> codes =
        Stream.concat(
                warnings.stream(),
                unscored.stream()
                    .filter(clause -> !instrumented.containsKey(clause))
                    .map(clause -> Warnings.nonScoringContext(clause.tag())))
            .collect(TreeSet::new, Set::add, Set::addAll);
    return new ShardStats(matchedDocs, params.exact(), tags, codes);
  }
}
