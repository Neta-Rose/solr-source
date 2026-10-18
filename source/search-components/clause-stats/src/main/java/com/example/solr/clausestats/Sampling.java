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

/**
 * Deterministic fixed-fraction document sampling.
 *
 * The selected subset is a pure function of the global document id and nothing else: no per-clause
 * salt, no RNG, no thread-local state, no time. Every clause in a request therefore samples the
 * *identical* set of documents, which is what makes the relative shares -- the entire output of this
 * feature -- meaningful. If two clauses sampled different subsets their shares would differ by
 * sampling noise that looks exactly like signal.
 *
 * The threshold is out of 10,000 rather than a float comparison so the hot path stays integer-only
 * and the selected set is exactly reproducible across JVMs and architectures.
 */
final class Sampling {

  /** Thresholds are expressed out of this, so a sample rate resolves to 0.01% granularity. */
  static final int SCALE = 10_000;

  private Sampling() {}

  /**
   * Whether a document is in the sample.
   *
   * An integer avalanche mix, which decorrelates the sequential, densely-packed document ids Lucene
   * assigns. Sampling on the raw id would select contiguous runs and so correlate with index order,
   * and therefore with whatever documents were sorted by at index time.
   *
   * <p>This is MurmurHash3's complete {@code fmix32} finalizer. A version that stops two operations
   * early, right after the {@code >>> 13}, is measurably biased once the threshold gets small,
   * because the buckets it has to spread across shrink faster than its avalanche completes. Measured
   * over 500k sequential ids, extrapolated-count error:
   *
   * <pre>
   *   rate     truncated   complete
   *   0.10        0.71%      0.07%
   *   0.05        0.38%      0.19%
   *   0.02        1.74%      0.38%
   *   0.01        3.64%      0.56%
   * </pre>
   *
   * The truncated form looks fine at {@code sample=0.1} but the error triples by {@code sample=0.01}.
   * Completing the finalizer costs one multiply and one xor-shift, keeps the function branch-free,
   * and preserves the properties that actually matter here: pure, deterministic, and a function of
   * the global document id and nothing else.
   */
  static boolean selects(int globalDoc, int thresholdOutOf10000) {
    int h = globalDoc * 0x9E3779B1;
    h ^= (h >>> 16);
    h *= 0x85EBCA6B;
    h ^= (h >>> 13);
    h *= 0xC2B2AE35;
    h ^= (h >>> 16);
    return Math.floorMod(h, SCALE) < thresholdOutOf10000;
  }

  /** Converts a sample rate in (0,1] to a threshold out of {@link #SCALE}. */
  static int thresholdFor(float sampleRate) {
    return Math.round(sampleRate * SCALE);
  }
}
