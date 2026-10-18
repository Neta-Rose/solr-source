package com.example.solr.clausestats;

import java.io.IOException;
import org.apache.lucene.search.Scorer;

final class CountingTapScorer extends TapScorer {

  CountingTapScorer(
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
      }
    }
    return score;
  }
}
