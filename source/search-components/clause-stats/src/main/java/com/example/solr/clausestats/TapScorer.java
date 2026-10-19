package com.example.solr.clausestats;

import java.io.IOException;
import java.util.Collection;
import org.apache.lucene.search.DocAndFloatFeatureBuffer;
import org.apache.lucene.search.FilterScorer;
import org.apache.lucene.search.Scorer;
import org.apache.lucene.util.Bits;

/**
 * Records every document the inner scorer scores, whether one at a time through {@link #score()} or
 * in batches through {@link #nextDocsAndScores}, and delegates the {@link Scorer} members that
 * {@link FilterScorer} leaves at wrong-but-plausible defaults. Pruning hints are suppressed when
 * counts must be exact.
 */
abstract sealed class TapScorer extends FilterScorer permits ScoringTapScorer, CountingTapScorer {

  final LeafAccumulator accumulator;
  private final boolean exact;

  TapScorer(Scorer in, LeafAccumulator accumulator, boolean exact) {
    super(in);
    this.accumulator = accumulator;
    this.exact = exact;
  }

  abstract void record(int doc, float score);

  @Override
  public final float score() throws IOException {
    float score = in.score();
    record(in.docID(), score);
    return score;
  }

  @Override
  public final void nextDocsAndScores(int upTo, Bits liveDocs, DocAndFloatFeatureBuffer buffer)
      throws IOException {
    in.nextDocsAndScores(upTo, liveDocs, buffer);
    for (int i = 0; i < buffer.size; i++) {
      record(buffer.docs[i], buffer.features[i]);
    }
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
