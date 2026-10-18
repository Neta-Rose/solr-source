package com.example.solr.clausestats;

import java.io.IOException;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.FilterWeight;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.Weight;

/**
 * Routes every scorer through the tap. {@link FilterWeight} would otherwise delegate {@code
 * scorerSupplier}, {@code count} and {@code isCacheable} to the inner weight, and each of those
 * lets the inner clause be evaluated without ever entering the tap.
 */
final class TapWeight extends FilterWeight {

  private final ClauseAccumulator accumulator;
  private final CollectMode collect;
  private final ClauseStatsParams params;

  TapWeight(
      TapQuery query,
      Weight inner,
      ClauseAccumulator accumulator,
      CollectMode collect,
      ClauseStatsParams params) {
    super(query, inner);
    this.accumulator = accumulator;
    this.collect = collect;
    this.params = params;
  }

  @Override
  public ScorerSupplier scorerSupplier(LeafReaderContext context) throws IOException {
    ScorerSupplier inner = in.scorerSupplier(context);
    return inner == null
        ? null
        : new TapScorerSupplier(
            inner, accumulator.forLeaf(context.ord), collect, context.docBase, params);
  }

  @Override
  public int count(LeafReaderContext context) {
    return -1;
  }

  @Override
  public boolean isCacheable(LeafReaderContext context) {
    return false;
  }
}
