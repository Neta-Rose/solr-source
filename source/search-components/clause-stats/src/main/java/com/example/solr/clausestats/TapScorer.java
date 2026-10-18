package com.example.solr.clausestats;

import java.io.IOException;
import java.util.Collection;
import org.apache.lucene.search.FilterScorer;
import org.apache.lucene.search.Scorer;

/**
 * Delegates the {@link Scorer} members that {@link FilterScorer} leaves at wrong-but-plausible
 * defaults, and suppresses pruning hints when counts must be exact. {@code nextDocsAndScores} is
 * intentionally inherited: the default calls {@link #score()} virtually, keeping the tap live.
 */
abstract sealed class TapScorer extends FilterScorer permits ScoringTapScorer, CountingTapScorer {

  final LeafAccumulator accumulator;
  final int docBase;
  final int sampleThreshold;
  private final boolean exact;

  TapScorer(
      Scorer in, LeafAccumulator accumulator, int docBase, int sampleThreshold, boolean exact) {
    super(in);
    this.accumulator = accumulator;
    this.docBase = docBase;
    this.sampleThreshold = sampleThreshold;
    this.exact = exact;
  }

  final boolean sampled(int doc) {
    return sampleThreshold == Sampling.SCALE || Sampling.selects(docBase + doc, sampleThreshold);
  }

  @Override
  public float getMaxScore(int upTo) throws IOException {
    return in.getMaxScore(upTo);
  }

  @Override
  public int advanceShallow(int target) throws IOException {
    return in.advanceShallow(target);
  }

  @Override
  public float smoothingScore(int docId) throws IOException {
    return in.smoothingScore(docId);
  }

  @Override
  public Collection<ChildScorable> getChildren() throws IOException {
    return in.getChildren();
  }

  @Override
  public void setMinCompetitiveScore(float minScore) throws IOException {
    if (!exact) {
      in.setMinCompetitiveScore(minScore);
    }
  }
}
