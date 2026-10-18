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
 * Counters for one tag on one segment.
 *
 * Plain mutable fields on purpose. Exactly one thread ever writes an instance -- Lucene constructs a
 * scorer per (weight, leaf) and drives it from a single thread -- and the reduction across leaves
 * happens once, at the end of the request, on the request thread, after those threads have joined.
 * There must be no {@code synchronized}, no atomic, and no {@code LongAdder} here or in the scorers:
 * the whole justification for this design over one query facet per clause is that the per-document
 * cost is a compare and a few adds. {@code ScorerHotPathTest} asserts that against the bytecode.
 *
 * <p><b>Do not try to derive sole-match attribution from these fields.</b> For large disjunctions
 * Lucene uses the bulk {@code BooleanScorer}, which iterates clause-by-clause across ~2048-document
 * windows rather than document-by-document. Any design that assumes "all clauses for document D are
 * visited consecutively" -- which is what an O(1) streaming sole-match counter needs -- is silently
 * broken by that path. Sole-match would need per-segment resident arrays instead; not implemented.
 */
final class LeafAccum {

  /** Documents tapped (post-sampling). */
  long n;

  /** Sum of this clause's score contribution. Unused when collecting counts only. */
  double sum;

  /** Sum of squares, so stddev can be derived at merge time without a second pass. */
  double sumSq;

  /** Largest single-document contribution seen. Never extrapolated when sampling. */
  float max;

  /**
   * Guards against double counting.
   *
   * {@code score()} may legitimately be called more than once for the same document -- score-caching
   * wrappers and some collector paths do exactly that. Without this guard the error correlates with
   * query structure, so it does not look like a bug, it looks like a finding. Starts at -1 because
   * document 0 is a valid id.
   */
  int lastDoc = -1;
}
