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

import org.apache.lucene.search.Scorer;
import org.apache.lucene.search.ScorerSupplier;

import java.io.IOException;

/**
 * Wraps {@link ScorerSupplier#get} so every scorer handed out is tapped.
 *
 * <p>{@link #bulkScorer()} is deliberately <b>not</b> overridden. The inherited default builds a
 * bulk scorer on top of {@link #get}, so the tap is preserved; delegating to the inner supplier
 * instead would hand back a bulk scorer over the untapped inner scorer and silently bypass
 * everything. Same family of mistake as {@code Weight.bulkScorer}, but here the compiler will not
 * stop you -- see README.md's "Lucene 10 API notes" section.
 */
final class TapScorerSupplier extends ScorerSupplier {

  private final ScorerSupplier in;
  private final LeafAccum accum;
  private final CollectMode collect;
  private final int docBase;
  private final ClauseStatsConfig config;

  TapScorerSupplier(
      ScorerSupplier in,
      LeafAccum accum,
      CollectMode collect,
      int docBase,
      ClauseStatsConfig config) {
    this.in = in;
    this.accum = accum;
    this.collect = collect;
    this.docBase = docBase;
    this.config = config;
  }

  /**
   * The collect mode is resolved here, once per segment, so the returned scorer's {@code score()}
   * contains no configuration branch at all. That is the entire reason there are two scorer classes
   * rather than one with an {@code if}.
   */
  @Override
  public Scorer get(long leadCost) throws IOException {
    Scorer inner = in.get(leadCost);
    int threshold = config.sampleThreshold();
    boolean exact = config.exact();
    return collect == CollectMode.SCORE
        ? new ScoringTapScorer(inner, accum, docBase, threshold, exact)
        : new CountingTapScorer(inner, accum, docBase, threshold, exact);
  }

  /**
   * Delegated unchanged. The cost drives the parent's choice of iteration strategy -- which clause
   * leads a conjunction, whether a disjunction goes bulk -- so misreporting it would change how the
   * query executes, and this feature must not.
   */
  @Override
  public long cost() {
    return in.cost();
  }

  /**
   * A pruning hint: it tells the inner scorer it may use block-max to skip non-competitive
   * documents. Suppressed under {@code exact=true} because skipped documents are never scored and
   * would be missing from the counts; passed through under {@code exact=false}, where the response
   * says the counts are lower bounds.
   */
  @Override
  public void setTopLevelScoringClause() throws IOException {
    if (!config.exact()) {
      in.setTopLevelScoringClause();
    }
  }
}
