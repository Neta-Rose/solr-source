package com.example.solr.clausestats;

import org.apache.lucene.search.Scorer;

final class CountingTapScorer extends TapScorer {

  CountingTapScorer(Scorer in, LeafAccumulator accumulator, boolean exact) {
    super(in, accumulator, exact);
  }

  @Override
  void record(int doc, float score) {
    if (doc != accumulator.lastDoc) {
      accumulator.lastDoc = doc;
      accumulator.docCount++;
    }
  }
}
