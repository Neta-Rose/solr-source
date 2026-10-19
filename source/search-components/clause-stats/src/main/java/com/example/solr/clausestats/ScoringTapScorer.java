package com.example.solr.clausestats;

import org.apache.lucene.search.Scorer;

final class ScoringTapScorer extends TapScorer {

  ScoringTapScorer(Scorer in, LeafAccumulator accumulator, boolean exact) {
    super(in, accumulator, exact);
  }

  @Override
  void record(int doc, float score) {
    if (doc != accumulator.lastDoc) {
      accumulator.lastDoc = doc;
      accumulator.docCount++;
      accumulator.scoreSum += score;
      accumulator.scoreSumSq += (double) score * score;
      if (score > accumulator.scoreMax) {
        accumulator.scoreMax = score;
      }
    }
  }
}
