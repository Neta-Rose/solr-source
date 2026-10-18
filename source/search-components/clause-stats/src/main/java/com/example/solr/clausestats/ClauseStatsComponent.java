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

import org.apache.solr.common.params.ShardParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.core.PluginInfo;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.handler.component.SearchComponent;
import org.apache.solr.handler.component.ShardRequest;
import org.apache.solr.handler.component.ShardResponse;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.search.SortSpec;
import org.apache.solr.search.stats.LocalStatsCache;
import org.apache.solr.search.stats.StatsCache;

/**
 * Wires the accumulator into the request lifecycle and emits the {@code clauseStats} section.
 *
 * Registered as a {@code last-component} so it runs after the query has executed and the
 * accumulator is populated.
 */
public class ClauseStatsComponent extends SearchComponent {

  public static final String COMPONENT_NAME = "clauseStats";

  /** Response key, and the key the merger lives under in the request context. */
  private static final String SECTION = "clauseStats";

  private static final String MERGER_KEY = "clauseStats.merger";

  @Override
  public void prepare(ResponseBuilder rb) {
    if (!rb.req.getParams().getBool(ClauseStatsConfig.ENABLE, false)) {
      return;
    }
    ClauseStatsConfig cfg = ClauseStatsConfig.parse(rb.req.getParams());
    rb.req.getContext().put(ClauseStats.KEY, new ClauseStats(cfg));

    // The tap measures at score() time, so the query has to actually be scored. Solr computes scores
    // only when something asks for them -- fl=score, or a sort that includes score -- so at rows=0
    // it would otherwise pick a non-scoring mode, every tagged clause would take the non-scoring path
    // below, and the response would be empty even though exact counts are expected regardless of
    // rows. Ask for scores explicitly to cover that case.
    //
    // NOT under a pure field sort, though. There Solr collects without scores and then makes a
    // SECOND pass to fill in the score of each returned document, so every returned document enters
    // score() twice and is counted twice: measured inflation is exactly `rows` (667 -> 677 at
    // rows=10, 667 -> 1334 at rows=1000). LeafAccum.lastDoc only dedupes consecutive calls within
    // one traversal and cannot see across passes. Forcing scores here would therefore buy
    // attribution at the cost of counts that are wrong by a small, entirely plausible margin --
    // precisely the failure this feature exists to prevent. Leaving them alone means the clause
    // takes the non-scoring path and says so via the tag_in_non_scoring_context warning. See
    // README.md's "Non-scoring contexts" section.
    if (!isPureFieldSort(rb)) {
      rb.setFieldFlags(rb.getFieldFlags() | SolrIndexSearcher.GET_SCORES);
    }

    if (cfg.exact()) {
      // Force exhaustive collection so block-max pruning cannot skip scoring a clause for documents
      // that match but cannot reach the top-k. TapQuery.createWeight independently throws if a
      // pruning score mode still reaches it: one mechanism to make it right, one to guarantee it is
      // never silently wrong.
      rb.setNeedDocSet(true);
    }
  }

  @Override
  public void process(ResponseBuilder rb) {
    ClauseStats stats = (ClauseStats) rb.req.getContext().get(ClauseStats.KEY);
    if (stats == null) {
      return;
    }
    NamedList<Object> raw = stats.toShardNamedList(matchedDocs(rb));

    // A shard returns raw sums; only the coordinator derives shares. The single-node path routes
    // through the merger too, so both produce the identical response shape.
    //
    // The discriminator is isShard, NOT rb.isDistributed(). isDistrib means "this node is fanning
    // the request out", which is true on the coordinator and *false* on each shard serving a
    // sub-request -- the exact inverse of what is needed here. Getting this wrong makes every shard
    // emit an already-derived payload; docCount and scoreSum survive because they happen to be
    // additive, but scoreSumSq is not part of the derived shape at all, so it arrives as 0 and every
    // scoreStddev in a distributed response silently comes back 0.0. Caught only by running against
    // a real multi-shard collection.
    boolean isShardRequest = rb.req.getParams().getBool(ShardParams.IS_SHARD, false);
    rb.rsp.add(
        SECTION, isShardRequest ? raw : ClauseStatsMerger.single(raw, stats.config()));
  }

  @Override
  public void modifyRequest(ResponseBuilder rb, SearchComponent who, ShardRequest sreq) {
    if ((sreq.purpose & ShardRequest.PURPOSE_GET_TOP_IDS) == 0) {
      return;
    }
    if (!rb.req.getParams().getBool(ClauseStatsConfig.ENABLE, false)) {
      return;
    }
    ClauseStatsConfig.forwardTo(sreq.params, rb.req.getParams());
  }

  @Override
  public void handleResponses(ResponseBuilder rb, ShardRequest sreq) {
    // Only the top-ids phase executes the query. GET_FIELDS just fetches stored fields for ids
    // already chosen, so merging it too would double every count. distrib.singlePass=true collapses
    // the phases and is covered by the same guard.
    if ((sreq.purpose & ShardRequest.PURPOSE_GET_TOP_IDS) == 0) {
      return;
    }
    ClauseStatsMerger merger = merger(rb);
    if (merger == null) {
      return;
    }
    for (ShardResponse r : sreq.responses) {
      if (r.getSolrResponse() == null || r.getSolrResponse().getResponse() == null) {
        continue;
      }
      merger.accept(r.getShard(), r.getSolrResponse().getResponse().get(SECTION));
    }
  }

  @Override
  public void finishStage(ResponseBuilder rb) {
    // getStage(), not rb.stage directly: the field is private in Solr 10.
    if (rb.getStage() != ResponseBuilder.STAGE_GET_FIELDS) {
      return;
    }
    ClauseStatsMerger merger = (ClauseStatsMerger) rb.req.getContext().get(MERGER_KEY);
    if (merger != null) {
      rb.rsp.add(SECTION, merger.toNamedList());
    }
  }

  /**
   * Whether the request sorts by fields only, with no relevance component.
   *
   * That is the shape that triggers Solr's separate score-filling pass over the returned page. Runs
   * in prepare(), after QueryComponent has parsed the sort -- this component is registered as a
   * last-component, so the SortSpec is already on the ResponseBuilder.
   */
  private static boolean isPureFieldSort(ResponseBuilder rb) {
    SortSpec spec = rb.getSortSpec();
    return spec != null && spec.getSort() != null && !spec.includesScore();
  }

  /**
   * The size of the result set this shard produced, which is the denominator for every docShare.
   *
   * Deliberately not {@code rb.getNumberDocumentsFound()}: that reads {@code _responseDocs}, the
   * merged {@link org.apache.solr.common.SolrDocumentList} that only the distributed path
   * populates, so on a single node it silently returns 0 and every share comes out as 0.
   */
  private static long matchedDocs(ResponseBuilder rb) {
    if (rb.getResults() != null && rb.getResults().docList != null) {
      return rb.getResults().docList.matches();
    }
    if (rb.getResults() != null && rb.getResults().docSet != null) {
      return rb.getResults().docSet.size();
    }
    return rb.getNumberDocumentsFound();
  }

  /** The request-scoped merger, created on first use. */
  private ClauseStatsMerger merger(ResponseBuilder rb) {
    if (!rb.req.getParams().getBool(ClauseStatsConfig.ENABLE, false)) {
      return null;
    }
    ClauseStatsMerger merger = (ClauseStatsMerger) rb.req.getContext().get(MERGER_KEY);
    if (merger == null) {
      merger =
          new ClauseStatsMerger(
              ClauseStatsConfig.parse(rb.req.getParams()), hasGlobalStats(rb.req));
      rb.req.getContext().put(MERGER_KEY, merger);
    }
    return merger;
  }

  /**
   * Whether collection-wide term statistics are in force.
   *
   * Reads the configured {@code statsCache} plugin declaration without instantiating one. The
   * default, and {@link LocalStatsCache} explicitly, mean per-shard IDF: scores from different
   * shards are then on different scales and summing them is meaningless, so {@link
   * ClauseStatsMerger} drops all score-derived fields and warns when this returns false.
   */
  private static boolean hasGlobalStats(SolrQueryRequest req) {
    if (req.getCore() == null) {
      return false;
    }
    PluginInfo info = req.getCore().getSolrConfig().getPluginInfo(StatsCache.class.getName());
    if (info == null || info.className == null || info.className.isEmpty()) {
      return false;
    }
    return !info.className.endsWith(LocalStatsCache.class.getSimpleName());
  }

  @Override
  public String getDescription() {
    return "per-clause attribution stats";
  }
}
