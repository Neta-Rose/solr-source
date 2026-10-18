package com.example.solr.clausestats;

/**
 * One clause's counters on one segment. Written by a single scoring thread through plain fields,
 * read once after scoring has finished.
 */
final class LeafAccumulator {

  long docCount;
  double scoreSum;
  double scoreSumSq;
  float scoreMax;
  int lastDoc = -1;

  TagTotals totals(CollectMode collected) {
    return new TagTotals(collected, docCount, scoreSum, scoreSumSq, scoreMax);
  }
}
