package com.example.solr.clausestats;

/** Raw, additive per-tag sums. Everything reported is derived from these at merge time. */
record TagTotals(
    CollectMode collected, long docCount, double scoreSum, double scoreSumSq, float scoreMax) {

  static TagTotals empty(CollectMode collected) {
    return new TagTotals(collected, 0, 0, 0, 0f);
  }

  TagTotals plus(TagTotals other) {
    return new TagTotals(
        collected.and(other.collected),
        docCount + other.docCount,
        scoreSum + other.scoreSum,
        scoreSumSq + other.scoreSumSq,
        Math.max(scoreMax, other.scoreMax));
  }
}
