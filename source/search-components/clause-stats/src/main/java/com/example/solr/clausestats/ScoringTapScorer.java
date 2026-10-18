package com.example.solr.clausestats;

import java.io.IOException;
import org.apache.lucene.search.Scorer;

final class ScoringTapScorer extends TapScorer {

  ScoringTapScorer(
      Scorer in, LeafAccumulator accumulator, int docBase, int sampleThreshold, boolean exact) {
    super(in, accumulator, docBase, sampleThreshold, exact);
  }

  @Override
  public float score() throws IOException {
    float score = in.score();
    int doc = in.docID();
    if (doc != accumulator.lastDoc) {
      accumulator.lastDoc = doc;
      if (sampled(doc)) {
        accumulator.docCount++;
        accumulator.scoreSum += score;
        accumulator.scoreSumSq += (double) score * score;
        if (score > accumulator.scoreMax) {
          accumulator.scoreMax = score;
        }
      }
    }
    return score;
  }
}
