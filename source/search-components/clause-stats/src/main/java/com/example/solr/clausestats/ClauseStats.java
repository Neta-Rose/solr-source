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

import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;
import org.apache.solr.request.SolrRequestInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The per-request accumulator root, held in {@code req.getContext()}.
 *
 * One instance per request. {@link #accumFor} may be called concurrently, so the tag map is
 * concurrent; below it each {@link LeafAccum} is single-threaded. Nothing here is touched per
 * document -- the whole structure is resolved once per clause, at {@code createWeight} time.
 */
public final class ClauseStats {

  /** Key under which the instance lives in {@code SolrQueryRequest.getContext()}. */
  public static final String KEY = "clauseStats.accum";

  private final ClauseStatsConfig config;
  private final Map<String, TagAccum> tags = new ConcurrentHashMap<>();
  private final Set<String> warnings = ConcurrentHashMap.newKeySet();

  public ClauseStats(ClauseStatsConfig config) {
    this.config = config;
  }

  /**
   * The accumulator for the request running on this thread, or null if there is none.
   *
   * Allocation-free on the null path, which is the path taken by every query in a process where
   * nobody asked for clause stats.
   */
  static ClauseStats current() {
    SolrRequestInfo info = SolrRequestInfo.getRequestInfo();
    if (info == null || info.getReq() == null) {
      return null;
    }
    return (ClauseStats) info.getReq().getContext().get(KEY);
  }

  public ClauseStatsConfig config() {
    return config;
  }

  /** Whether this tag is instrumented at all. Evaluated once per clause, never per document. */
  boolean selects(String tag) {
    return config.tags().selects(tag);
  }

  /**
   * Registers a tag and returns its accumulator.
   *
   * If the same tag is used by several clauses they share one accumulator and aggregate together,
   * which is intentional. If those clauses disagree about the collect mode the tag is reported as
   * {@code count}: the score aggregates would only cover the subset of clauses that collected them,
   * and reporting a partial sum as though it were the tag's total would be exactly the kind of
   * plausible-but-wrong number this feature exists to avoid.
   */
  TagAccum accumFor(String tag, CollectMode mode) {
    return tags.compute(
        tag,
        (k, existing) -> {
          if (existing == null) {
            return new TagAccum(mode);
          }
          if (existing.collect() != mode) {
            existing.downgradeToCount();
          }
          return existing;
        });
  }

  /** Records a stable warning code, never a prose message. Duplicates collapse. */
  void warn(String code) {
    warnings.add(code);
  }

  /**
   * How many tags were actually instrumented.
   *
   * Equal to the number of entries the wire payload's {@code tags} list will carry, which is what
   * lets the merge side tell "genuinely no matches" apart from "this query never ran" (a
   * queryResultCache hit) purely from an empty list -- see {@link ClauseStatsMerger}.
   */
  public int registeredTagCount() {
    return tags.size();
  }

  public List<String> warnings() {
    List<String> out = new ArrayList<>(warnings);
    out.sort(null);
    return out;
  }

  /**
   * The raw shard-local payload: sums only.
   *
   * No shares, no means, no rollup, no sample extrapolation. Percentages do not compose across
   * shards, so deriving them here rather than in {@link ClauseStatsMerger} would be a correctness
   * bug, not a style preference.
   */
  public NamedList<Object> toShardNamedList(long matchedDocs) {
    NamedList<Object> out = new SimpleOrderedMap<>();

    NamedList<Object> totals = new SimpleOrderedMap<>();
    totals.add("matchedDocs", matchedDocs);
    totals.add("exact", config.exact());
    totals.add("sampleRate", config.sample());
    out.add("totals", totals);

    // TreeMap so the tag order in the payload is deterministic across shards and runs.
    NamedList<Object> tagList = new SimpleOrderedMap<>();
    for (Map.Entry<String, TagAccum> e : new TreeMap<>(tags).entrySet()) {
      TagAccum accum = e.getValue();
      TagAccum.Totals t = accum.reduce();
      NamedList<Object> tag = new SimpleOrderedMap<>();
      tag.add("collected", accum.collect().wireName());
      tag.add("docCount", t.docCount());
      if (accum.collect() == CollectMode.SCORE) {
        tag.add("scoreSum", t.scoreSum());
        tag.add("scoreSumSq", t.scoreSumSq());
        tag.add("scoreMax", t.scoreMax());
      }
      tagList.add(e.getKey(), tag);
    }
    out.add("tags", tagList);

    out.add("warnings", warnings());
    return out;
  }
}
