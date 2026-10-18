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

import org.apache.lucene.search.FilterScorer;
import org.apache.lucene.search.Scorable;
import org.apache.lucene.search.Scorer;

import java.io.IOException;
import java.util.Collection;

/**
 * Everything a tapped scorer must delegate, so the two concrete scorers contain nothing but
 * {@code score()}.
 *
 * <p>{@link FilterScorer} gives us {@code docID()}, {@code iterator()} and
 * {@code twoPhaseIterator()} as {@code final} delegators -- correct for free. It does <b>not</b>
 * cover the four members below, each of which silently returns a wrong constant if left inherited.
 * They were found by disassembling Lucene 10.3.2 rather than assumed; see README.md's "Lucene 10
 * API notes" section.
 *
 * <p>{@code nextDocsAndScores(int, Bits, DocAndFloatFeatureBuffer)} is deliberately <b>not</b>
 * overridden. It is a bulk doc+score API added in Lucene 10 -- exactly the shape of thing that
 * bypasses a tap. Disassembly settles it: the
 * {@link Scorer} default fills the caller's buffer from {@code this.score()}, called
 * <em>virtually</em>, while taking docs from the {@code final} delegating {@code iterator()}.
 * Inheriting it therefore keeps the tap live and the doc/score pairing right. Delegating it to
 * {@code in} would write the inner scorer's values straight past us: empty accumulator, no
 * exception, no log line.
 */
abstract class TapScorerBase extends FilterScorer {

  final LeafAccum accum;
  final int docBase;

  /** Out of {@link Sampling#SCALE}; {@code SCALE} itself means "tap every document". */
  final int sampleThreshold;

  private final boolean exact;

  TapScorerBase(Scorer in, LeafAccum accum, int docBase, int sampleThreshold, boolean exact) {
    super(in);
    this.accum = accum;
    this.docBase = docBase;
    this.sampleThreshold = sampleThreshold;
    this.exact = exact;
  }

  /**
   * Delegated unchanged.
   *
   * An earlier draft of the design proposed returning +infinity to make the clause permanently
   * "essential" and so unskippable by block-max WAND. That is a technically valid upper bound, but
   * it flows into {@code WANDScorer}'s fixed-point score scaling and correctness should not rest on
   * its behaviour there. The {@code exact=true} guarantee comes from forcing an exhaustive score
   * mode and failing loudly when that does not hold, not from manipulating score bounds.
   */
  @Override
  public float getMaxScore(int upTo) throws IOException {
    return in.getMaxScore(upTo);
  }

  /**
   * Must be delegated explicitly: {@link FilterScorer} does not override it, and the {@link Scorer}
   * default returns {@code Integer.MAX_VALUE} -- claiming the current max score stays valid to the
   * end of the index, which would quietly defeat block-max skipping in the parent.
   */
  @Override
  public int advanceShallow(int target) throws IOException {
    return in.advanceShallow(target);
  }

  /**
   * Must be delegated explicitly: the {@link Scorable} default returns {@code 0.0f} rather than
   * consulting the inner scorer.
   */
  @Override
  public float smoothingScore(int docId) throws IOException {
    return in.smoothingScore(docId);
  }

  /**
   * Delegated so {@code debugQuery} and explain output keep showing the real child scorers. The
   * {@link Scorable} default returns an empty list, which would silently flatten them.
   */
  @Override
  public Collection<ChildScorable> getChildren() throws IOException {
    return in.getChildren();
  }

  /**
   * A pruning hint. Suppressed under {@code exact=true}: raising the minimum competitive score lets
   * the inner scorer skip documents entirely, and a skipped document is never scored and so never
   * counted. Passed through under {@code exact=false}, where the response advertises the counts as
   * lower bounds.
   */
  @Override
  public void setMinCompetitiveScore(float minScore) throws IOException {
    if (!exact) {
      in.setMinCompetitiveScore(minScore);
    }
  }
}
