package com.example.solr.clausestats;

import java.io.IOException;
import org.apache.lucene.search.Scorer;
import org.apache.lucene.search.ScorerSupplier;

/**
 * Hands out tapped scorers. {@code bulkScorer()} is intentionally inherited: the default builds on
 * {@link #get}, whereas delegating it would return a bulk scorer over the untapped inner scorer.
 */
final class TapScorerSupplier extends ScorerSupplier {

  private final ScorerSupplier in;
  private final LeafAccumulator accumulator;
  private final CollectMode collect;
  private final int docBase;
  private final ClauseStatsParams params;

  TapScorerSupplier(
      ScorerSupplier in,
      LeafAccumulator accumulator,
      CollectMode collect,
      int docBase,
      ClauseStatsParams params) {
    this.in = in;
    this.accumulator = accumulator;
    this.collect = collect;
    this.docBase = docBase;
    this.params = params;
  }

  @Override
  public Scorer get(long leadCost) throws IOException {
    Scorer inner = in.get(leadCost);
    return switch (collect) {
      case SCORE ->
          new ScoringTapScorer(
              inner, accumulator, docBase, params.sampleThreshold(), params.exact());
      case COUNT ->
          new CountingTapScorer(
              inner, accumulator, docBase, params.sampleThreshold(), params.exact());
    };
  }

  @Override
  public long cost() {
    return in.cost();
  }

  @Override
  public void setTopLevelScoringClause() throws IOException {
    if (!params.exact()) {
      in.setTopLevelScoringClause();
    }
  }
}
