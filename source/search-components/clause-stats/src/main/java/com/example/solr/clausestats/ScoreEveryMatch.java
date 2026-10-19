package com.example.solr.clausestats;

import java.io.IOException;
import java.util.Optional;
import org.apache.lucene.search.FilterScorable;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.Scorable;
import org.apache.lucene.search.ScoreMode;
import org.apache.solr.search.DelegatingCollector;
import org.apache.solr.search.ExtendedQueryBase;
import org.apache.solr.search.PostFilter;

/**
 * A post filter that keeps every document and scores each one exactly once during the main search,
 * whatever the sort. Taps observe a clause only when it is scored, so this makes counts complete in
 * a single pass; the score is cached for the collectors behind it.
 */
final class ScoreEveryMatch extends ExtendedQueryBase implements PostFilter {

  static final ScoreEveryMatch INSTANCE = new ScoreEveryMatch();

  private ScoreEveryMatch() {
    setCache(false);
    setCost(Integer.MAX_VALUE);
  }

  @Override
  public DelegatingCollector getFilterCollector(IndexSearcher searcher) {
    Optional<ClauseStatsContext> stats = ClauseStatsContext.current();
    return new DelegatingCollector() {
      private CurrentScore current;
      private long matches;

      @Override
      public ScoreMode scoreMode() {
        return ScoreMode.COMPLETE;
      }

      @Override
      public void setScorer(Scorable scorer) throws IOException {
        current = new CurrentScore(scorer);
        super.setScorer(current);
      }

      @Override
      public void collect(int doc) throws IOException {
        current.compute();
        matches++;
        super.collect(doc);
      }

      @Override
      public void complete() throws IOException {
        stats.ifPresent(s -> s.matched(matches));
        super.complete();
      }
    };
  }

  /** Hands collectors downstream the score already computed for the current document. */
  private static final class CurrentScore extends FilterScorable {
    private float value;

    CurrentScore(Scorable in) {
      super(in);
    }

    void compute() throws IOException {
      value = in.score();
    }

    @Override
    public float score() {
      return value;
    }
  }

  @Override
  public void visit(QueryVisitor visitor) {
    visitor.visitLeaf(this);
  }

  @Override
  public String toString(String field) {
    return "clauseStats.scoreEveryMatch";
  }

  @Override
  public boolean equals(Object other) {
    return sameClassAs(other);
  }

  @Override
  public int hashCode() {
    return classHash();
  }
}
