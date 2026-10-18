package com.example.solr.clausestats;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One tapped clause's counters, one {@link LeafAccumulator} per segment. */
final class ClauseAccumulator {

  private final CollectMode collected;
  private final Map<Integer, LeafAccumulator> leaves = new ConcurrentHashMap<>();

  ClauseAccumulator(CollectMode collected) {
    this.collected = collected;
  }

  LeafAccumulator forLeaf(int ord) {
    return leaves.computeIfAbsent(ord, unused -> new LeafAccumulator());
  }

  TagTotals totals() {
    return leaves.values().stream()
        .map(leaf -> leaf.totals(collected))
        .reduce(TagTotals.empty(collected), TagTotals::plus);
  }
}
