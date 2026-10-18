/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.example.solr.clausestats;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Accumulator for one tag across one request's segments.
 *
 * {@link #forLeaf} may be called concurrently, because Solr can build per-leaf scorers on an
 * executor, so the slot map is concurrent. Each slot it hands out is then written by a single
 * thread; see {@link LeafAccum}.
 */
final class TagAccum {

  private final Map<Integer, LeafAccum> leaves = new ConcurrentHashMap<>();

  /**
   * What this tag reports having collected.
   *
   * Written only from {@code createWeight}, read only when building the response -- never on the
   * per-document path, so a plain volatile costs nothing. It is not what selects the scorer; the
   * scorer is chosen from the mode passed to {@code TapWeight}, which is why the hot path carries no
   * configuration branch.
   */
  private volatile CollectMode collect;

  TagAccum(CollectMode collect) {
    this.collect = collect;
  }

  /** The mode this tag reports; see {@link ClauseStats#accumFor}. */
  CollectMode collect() {
    return collect;
  }

  /**
   * Reports this tag as count-only, because clauses sharing it disagreed about the collect mode and
   * its score aggregates therefore cover only some of them.
   */
  void downgradeToCount() {
    collect = CollectMode.COUNT;
  }

  /** The slot for one segment, keyed by {@code LeafReaderContext.ord}. */
  LeafAccum forLeaf(int ord) {
    return leaves.computeIfAbsent(ord, k -> new LeafAccum());
  }

  /**
   * Reduces every segment slot into one total.
   *
   * Called once, at the end of the request, on the request thread, after all scoring has finished.
   */
  Totals reduce() {
    long n = 0;
    double sum = 0;
    double sumSq = 0;
    float max = 0;
    for (LeafAccum a : leaves.values()) {
      n += a.n;
      sum += a.sum;
      sumSq += a.sumSq;
      if (a.max > max) {
        max = a.max;
      }
    }
    return new Totals(n, sum, sumSq, max);
  }

  /** Reduced per-tag counters, still raw sums -- no shares, no means. */
  record Totals(long docCount, double scoreSum, double scoreSumSq, float scoreMax) {}
}
