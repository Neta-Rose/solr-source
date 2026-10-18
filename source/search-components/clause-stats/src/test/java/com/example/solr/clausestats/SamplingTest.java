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

import org.apache.lucene.tests.util.LuceneTestCase;

/** The sampling function is deterministic, unbiased, and identical for every clause. */
public class SamplingTest extends LuceneTestCase {

  private static final int N = 500_000;

  /**
   * The test that catches per-clause salt creeping into the sampling function.
   *
   * The function takes only the global doc id, so any two clauses evaluating it see exactly the same
   * subset. If it ever gained a per-clause parameter, relative shares -- the entire output of this
   * feature -- would differ by sampling noise that is indistinguishable from signal.
   */
  public void testSelectionDependsOnlyOnTheDocId() {
    int threshold = Sampling.thresholdFor(0.1f);
    for (int doc = 0; doc < 10_000; doc++) {
      boolean first = Sampling.selects(doc, threshold);
      // Same input, repeatedly, including interleaved with other doc ids: must never vary.
      Sampling.selects(doc + 7919, threshold);
      assertEquals("doc " + doc, first, Sampling.selects(doc, threshold));
    }
  }

  /** Two "clauses" sampling the same corpus must report identical counts. */
  public void testTwoClausesOverTheSameCorpusAgree() {
    int threshold = Sampling.thresholdFor(0.05f);
    long clauseA = 0;
    long clauseB = 0;
    for (int doc = 0; doc < N; doc++) {
      if (Sampling.selects(doc, threshold)) {
        clauseA++;
      }
    }
    for (int doc = N - 1; doc >= 0; doc--) {
      // Reverse order, to prove nothing depends on call sequence or hidden state.
      if (Sampling.selects(doc, threshold)) {
        clauseB++;
      }
    }
    assertEquals(clauseA, clauseB);
  }

  /**
   * Extrapolated counts land within 3% of exact, on a fixed corpus so this cannot flake.
   *
   * Deliberately reaches below {@code sample=0.1} down to 0.01: the truncated hash-mix variant
   * described in {@link Sampling#selects} passes at 0.1 but fails here at 3.64%.
   */
  public void testExtrapolationAccuracy() {
    for (float rate : new float[] {0.5f, 0.25f, 0.1f, 0.05f, 0.02f, 0.01f}) {
      int threshold = Sampling.thresholdFor(rate);
      long sampled = 0;
      for (int doc = 0; doc < N; doc++) {
        if (Sampling.selects(doc, threshold)) {
          sampled++;
        }
      }
      double extrapolated = sampled / (double) rate;
      double error = Math.abs(extrapolated - N) / (double) N;
      assertTrue(
          "rate " + rate + " extrapolated to " + extrapolated + " (" + (error * 100) + "% off)",
          error < 0.03);
    }
  }

  /** A full sample selects literally everything; the hot path shortcuts this case anyway. */
  public void testFullRateSelectsEverything() {
    assertEquals(Sampling.SCALE, Sampling.thresholdFor(1.0f));
    for (int doc = 0; doc < 10_000; doc++) {
      assertTrue(Sampling.selects(doc, Sampling.SCALE));
    }
  }

  /** Negative hashes must not fall outside the bucket range; Math.floorMod is what guarantees it. */
  public void testHandlesDocIdsThatHashNegative() {
    int threshold = Sampling.thresholdFor(0.5f);
    for (int doc : new int[] {0, 1, Integer.MAX_VALUE, 1 << 30, 999_999_937}) {
      // Must simply not throw and must be stable.
      assertEquals(Sampling.selects(doc, threshold), Sampling.selects(doc, threshold));
    }
  }

  /** Selection must not correlate with index order, or it would correlate with index-time sorts. */
  public void testDoesNotSelectContiguousRuns() {
    int threshold = Sampling.thresholdFor(0.5f);
    int flips = 0;
    boolean prev = Sampling.selects(0, threshold);
    for (int doc = 1; doc < 10_000; doc++) {
      boolean cur = Sampling.selects(doc, threshold);
      if (cur != prev) {
        flips++;
      }
      prev = cur;
    }
    // A contiguous-run selector would flip only a handful of times across 10k ids.
    assertTrue("only " + flips + " flips; selection looks clustered", flips > 4000);
  }
}
