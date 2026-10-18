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

import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.FilterWeight;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.Weight;

import java.io.IOException;

/**
 * Wraps the inner weight's scorer supplier so the tap survives every path Lucene can take to a
 * score.
 *
 * <p>What is <em>not</em> here matters as much as what is; see README.md's "Lucene 10 API notes".
 *
 * <ul>
 *   <li>{@code Weight.bulkScorer(ctx)} is {@code final} in Lucene 10 and always routes through
 *       {@link #scorerSupplier}, so there is no way to accidentally bypass the tap through it.
 *   <li>{@code Weight.scorer(ctx)} is likewise {@code final} and routes through the supplier, so
 *       overriding it separately would be both impossible and unnecessary.
 *   <li>{@code explain} and {@code matches} are inherited from {@link FilterWeight}, which already
 *       delegates them to the inner weight -- debug output and highlighting stay untouched.
 * </ul>
 */
final class TapWeight extends FilterWeight {

  private final TagAccum accum;
  private final CollectMode collect;
  private final ClauseStatsConfig config;

  TapWeight(
      TapQuery query, Weight inner, TagAccum accum, CollectMode collect, ClauseStatsConfig config) {
    // The (Query, Weight) constructor sets parentQuery, so the final getQuery() returns the TapQuery.
    super(query, inner);
    this.accum = accum;
    this.collect = collect;
    this.config = config;
  }

  /**
   * The sole scorer entry point, and the one override the whole design depends on.
   *
   * {@link FilterWeight#scorerSupplier} delegates straight to the inner weight, so inheriting it
   * would hand callers the untapped supplier: the accumulator would come back empty with no
   * exception and no log line. {@code ClauseStatsFacetOracleTest} exists to catch exactly that.
   */
  @Override
  public ScorerSupplier scorerSupplier(LeafReaderContext ctx) throws IOException {
    ScorerSupplier inner = in.scorerSupplier(ctx);
    if (inner == null) {
      return null;
    }
    return new TapScorerSupplier(inner, accum.forLeaf(ctx.ord), collect, ctx.docBase, config);
  }

  /**
   * Never report an exact count.
   *
   * {@code Weight.count} exists so callers can answer "how many match?" without iterating. Answering
   * it means nothing is ever scored, so the tap records zero for a clause that matched plenty.
   * Returning -1 says "no cheap count available", forcing the iteration we are measuring.
   */
  @Override
  public int count(LeafReaderContext ctx) {
    return -1;
  }

  /**
   * Never cacheable.
   *
   * {@link FilterWeight} delegates this to the inner weight. If the inner weight said yes,
   * {@code LRUQueryCache} would serve a materialised {@code DocIdSet} on subsequent executions and
   * our scorer would never be constructed -- an empty accumulator that looks like zero matches.
   */
  @Override
  public boolean isCacheable(LeafReaderContext ctx) {
    return false;
  }
}
