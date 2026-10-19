package com.example.solr.clausestats;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Weight;
import org.apache.solr.common.SolrException;

/**
 * Tags an inner query for attribution. Immutable and request-agnostic: the request's accumulators
 * are resolved in {@link #createWeight}, and when nothing asks for clause stats the inner weight is
 * returned as is.
 */
public final class TapQuery extends Query {

  private final Query in;
  private final String tag;
  private final Optional<CollectMode> collect;

  public TapQuery(Query in, String tag, Optional<CollectMode> collect) {
    this.in = Objects.requireNonNull(in);
    this.tag = Objects.requireNonNull(tag);
    this.collect = Objects.requireNonNull(collect);
  }

  public String tag() {
    return tag;
  }

  public Query inner() {
    return in;
  }

  @Override
  public Weight createWeight(IndexSearcher searcher, ScoreMode mode, float boost)
      throws IOException {
    Weight inner = in.createWeight(searcher, mode, boost);
    return ClauseStatsContext.current()
        .filter(context -> context.observes(this))
        .flatMap(context -> tap(context, inner, mode))
        .orElse(inner);
  }

  private Optional<Weight> tap(ClauseStatsContext context, Weight inner, ScoreMode mode) {
    if (!mode.needsScores()) {
      context.unscored(this);
      return Optional.empty();
    }
    ClauseStatsParams params = context.params();
    if (params.exact() && !mode.isExhaustive()) {
      throw new SolrException(
          SolrException.ErrorCode.SERVER_ERROR,
          "clauseStats.exact=true but the query runs with pruning score mode " + mode);
    }
    CollectMode effective = params.collectFor(collect);
    return context
        .instrument(this, effective)
        .map(accumulator -> new TapWeight(this, inner, accumulator, effective, params));
  }

  @Override
  @SuppressWarnings("ReferenceEquality")
  public Query rewrite(IndexSearcher searcher) throws IOException {
    Query rewritten = in.rewrite(searcher);
    return rewritten == in ? this : new TapQuery(rewritten, tag, collect);
  }

  @Override
  public void visit(QueryVisitor visitor) {
    in.visit(visitor);
  }

  @Override
  public String toString(String field) {
    return "tap(" + tag + "," + in.toString(field) + ")";
  }

  @Override
  public boolean equals(Object other) {
    return sameClassAs(other)
        && tag.equals(((TapQuery) other).tag)
        && collect.equals(((TapQuery) other).collect)
        && in.equals(((TapQuery) other).in);
  }

  @Override
  public int hashCode() {
    return Objects.hash(classHash(), tag, collect, in);
  }
}
