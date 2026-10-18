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

import org.apache.solr.common.SolrException;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Merges raw shard payloads and derives everything reported.
 *
 * <p>All derivation lives here and nowhere else -- shares, dotted rollup, mean, stddev, sample
 * extrapolation. Shard payloads carry raw sums only, because percentages do not compose across
 * shards: averaging or summing per-shard percentages gives a wrong answer that still looks like a
 * percentage. The single-node path deliberately routes through {@link #single} so there is exactly
 * one implementation of the final response shape.
 *
 * <p>Takes and returns only {@link NamedList} and plain types, so the whole merge is unit-testable
 * with hand-built inputs and no running core.
 */
public final class ClauseStatsMerger {

  /** Warning codes reported in the response. Stable strings, never prose. */
  static final String W_LOWER_BOUNDS = "counts_are_lower_bounds";

  static final String W_SCORES_NOT_COMPARABLE = "scores_not_comparable_across_shards";
  static final String W_NO_CLAUSES = "no_clauses_instrumented_possible_cache_hit";

  /** Prefix of the per-tag non-scoring-context code; the tag name is appended. */
  static final String W_NON_SCORING_PREFIX = "tag_in_non_scoring_context:";

  private final ClauseStatsConfig config;
  private final boolean globalStats;

  private final Map<String, Agg> tags = new TreeMap<>();
  private final Set<String> shardsSeen = new HashSet<>();
  private final Set<String> warnings = new TreeSet<>();

  private long matchedDocs;
  private int shardCount;
  private boolean exact = true;

  /**
   * @param globalStats whether collection-wide term statistics are in force, i.e. a non-local
   *     {@code statsCache}. Without it, per-shard IDF puts each shard's scores on its own scale and
   *     summing them is meaningless.
   */
  public ClauseStatsMerger(ClauseStatsConfig config, boolean globalStats) {
    this.config = config;
    this.globalStats = globalStats;
  }

  /** Per-tag running totals, still raw. */
  private static final class Agg {
    long docCount;
    double scoreSum;
    double scoreSumSq;
    float scoreMax;

    /** Set if any shard collected counts only, which makes the score aggregates partial. */
    boolean anyCountOnly;
  }

  /**
   * Folds in one shard's payload.
   *
   * @throws SolrException if the same shard is merged twice -- a doubled number that still looks
   *     plausible is worse than a failed request.
   */
  @SuppressWarnings("unchecked")
  public void accept(String shard, Object payload) {
    if (!shardsSeen.add(shard)) {
      throw new SolrException(
          SolrException.ErrorCode.SERVER_ERROR,
          "clauseStats received two responses from shard "
              + shard
              + "; merging both would double its counts.");
    }
    if (!(payload instanceof NamedList)) {
      return;
    }
    NamedList<Object> in = (NamedList<Object>) payload;
    shardCount++;

    NamedList<Object> totals = (NamedList<Object>) in.get("totals");
    if (totals != null) {
      matchedDocs += longOf(totals.get("matchedDocs"));
      if (Boolean.FALSE.equals(totals.get("exact"))) {
        exact = false;
      }
    }

    Object rawWarnings = in.get("warnings");
    if (rawWarnings instanceof List<?> list) {
      for (Object w : list) {
        warnings.add(String.valueOf(w));
      }
    }

    NamedList<Object> tagList = (NamedList<Object>) in.get("tags");
    if (tagList == null) {
      return;
    }
    for (Map.Entry<String, Object> e : tagList) {
      if (!(e.getValue() instanceof NamedList)) {
        continue;
      }
      NamedList<Object> t = (NamedList<Object>) e.getValue();
      Agg a = tags.computeIfAbsent(e.getKey(), k -> new Agg());
      a.docCount += longOf(t.get("docCount"));

      String collected = String.valueOf(t.get("collected"));
      if (CollectMode.COUNT.wireName().equals(collected)) {
        // One shard collecting counts only makes the tag's score aggregates partial, so the merged
        // tag reports count for every shard rather than a sum covering some of them.
        a.anyCountOnly = true;
      } else {
        a.scoreSum += doubleOf(t.get("scoreSum"));
        a.scoreSumSq += doubleOf(t.get("scoreSumSq"));
        float max = (float) doubleOf(t.get("scoreMax"));
        if (max > a.scoreMax) {
          a.scoreMax = max;
        }
      }
    }
  }

  /**
   * The single-node path: one shard's raw payload, straight through the same derivation used for a
   * distributed merge, so both produce a byte-identical response shape.
   */
  public static NamedList<Object> single(NamedList<Object> raw, ClauseStatsConfig config) {
    ClauseStatsMerger m = new ClauseStatsMerger(config, true);
    m.accept("__local__", raw);
    return m.toNamedList();
  }

  /** Builds the final {@code clauseStats} response section. */
  public NamedList<Object> toNamedList() {
    // Per-shard IDF puts each shard's scores on a different scale; summing them is meaningless.
    boolean dropScores = shardCount > 1 && !globalStats;
    if (dropScores) {
      warnings.add(W_SCORES_NOT_COMPARABLE);
    }
    if (!exact) {
      warnings.add(W_LOWER_BOUNDS);
    }
    if (tags.isEmpty() && matchedDocs > 0 && !explainedByNonScoringContext()) {
      // Do not fabricate zeros: a queryResultCache hit means the query never executed, which is
      // indistinguishable from "genuinely no matches" unless it is called out. Suppressed when a
      // tag_in_non_scoring_context warning is already present, because then the emptiness is
      // explained and "possible cache hit" would send the reader down the wrong path.
      warnings.add(W_NO_CLAUSES);
    }

    // Sampling scales the sums back up. Ratios computed from raw values are extrapolation-invariant,
    // so mean and stddev are derived before scaling and are unaffected by it.
    //
    // The factor comes from the integer threshold actually used, not from the requested float rate.
    // Two reasons: the requested rate is a float, so 1/0.1f is 9.99999985 and would leave visible
    // dust on every extrapolated sum; and the threshold is what the sampler really applied, so if a
    // request for 0.15 quantised to 1500/10000 this scales by exactly that.
    double factor = (double) Sampling.SCALE / config.sampleThreshold();
    boolean sampling = config.sampling();

    double totalScore = 0;
    for (Agg a : tags.values()) {
      if (!a.anyCountOnly) {
        totalScore += a.scoreSum;
      }
    }

    NamedList<Object> out = new SimpleOrderedMap<>();

    NamedList<Object> totals = new SimpleOrderedMap<>();
    // Not extrapolated: this is the true result-set size from the search, not a sampled quantity.
    totals.add("matchedDocs", matchedDocs);
    if (!dropScores) {
      totals.add("scoreSum", scale(totalScore, factor, sampling));
    }
    totals.add("shards", shardCount);
    totals.add("exact", exact);
    totals.add("sampleRate", config.sample());
    totals.add("sampled", sampling);
    out.add("totals", totals);

    NamedList<Object> tagOut = new SimpleOrderedMap<>();
    for (Map.Entry<String, Agg> e : tags.entrySet()) {
      Agg a = e.getValue();
      boolean scored = !a.anyCountOnly && !dropScores;

      NamedList<Object> t = new SimpleOrderedMap<>();
      t.add(
          "collected",
          a.anyCountOnly ? CollectMode.COUNT.wireName() : CollectMode.SCORE.wireName());
      // Always "score": documents were counted at score() time. The field exists so a future
      // iterator-based mode is distinguishable without a breaking response change.
      t.add("basis", "score");
      t.add("docCount", sampling ? Math.round(a.docCount * factor) : a.docCount);
      t.add("docShare", ratio(a.docCount, matchedDocs));

      if (scored) {
        t.add("scoreSum", scale(a.scoreSum, factor, sampling));
        t.add("scoreShare", ratio(a.scoreSum, totalScore));
        // Deliberately NOT extrapolated: it is an observed maximum, and scaling a max is meaningless.
        t.add("scoreMax", a.scoreMax);
        double mean = a.docCount == 0 ? 0 : a.scoreSum / a.docCount;
        t.add("scoreMean", round(mean));
        t.add("scoreStddev", round(stddev(a.scoreSum, a.scoreSumSq, a.docCount)));
      }
      tagOut.add(e.getKey(), t);
    }
    out.add("tags", tagOut);

    if (config.rollup()) {
      out.add("rollup", rollup(factor, sampling, dropScores));
    }

    out.add("warnings", new ArrayList<>(warnings));
    return out;
  }

  /**
   * Sums each dotted prefix over its subtree.
   *
   * Keys are the proper prefixes of the observed tags, so a flat tag like {@code recency} produces
   * no rollup entry. A tag equal to a prefix ({@code content} alongside {@code content.phrase}) is
   * counted into that prefix, matching {@code content.**} subtree semantics.
   */
  private NamedList<Object> rollup(double factor, boolean sampling, boolean dropScores) {
    Set<String> prefixes = new TreeSet<>();
    for (String tag : tags.keySet()) {
      for (int i = tag.indexOf('.'); i >= 0; i = tag.indexOf('.', i + 1)) {
        prefixes.add(tag.substring(0, i));
      }
    }

    NamedList<Object> out = new SimpleOrderedMap<>();
    for (String prefix : prefixes) {
      long docs = 0;
      double score = 0;
      boolean anyScored = false;
      for (Map.Entry<String, Agg> e : tags.entrySet()) {
        String tag = e.getKey();
        if (!tag.equals(prefix) && !tag.startsWith(prefix + ".")) {
          continue;
        }
        docs += e.getValue().docCount;
        if (!e.getValue().anyCountOnly) {
          score += e.getValue().scoreSum;
          anyScored = true;
        }
      }
      NamedList<Object> r = new SimpleOrderedMap<>();
      // docCountSum, not docCount: this is a sum of per-clause counts, not a distinct-document
      // count. A document matching content.phrase and content.terms contributes 2. The field name
      // carries that warning -- do not rename it.
      r.add("docCountSum", sampling ? Math.round(docs * factor) : docs);
      if (anyScored && !dropScores) {
        r.add("scoreSum", scale(score, factor, sampling));
      }
      out.add(prefix, r);
    }
    return out;
  }

  /** Whether a non-scoring-context warning already accounts for there being no tags. */
  private boolean explainedByNonScoringContext() {
    for (String w : warnings) {
      if (w.startsWith(W_NON_SCORING_PREFIX)) {
        return true;
      }
    }
    return false;
  }

  /** Population stddev from the running sums; clamped at zero against float cancellation. */
  private static double stddev(double sum, double sumSq, long n) {
    if (n <= 0) {
      return 0;
    }
    double mean = sum / n;
    double variance = (sumSq / n) - (mean * mean);
    return variance <= 0 ? 0 : Math.sqrt(variance);
  }

  private static Object scale(double v, double factor, boolean sampling) {
    return sampling ? round(v * factor) : round(v);
  }

  /** Ratios are computed from raw counts, so sampling cancels out of numerator and denominator. */
  private static double ratio(double part, double whole) {
    return whole <= 0 ? 0.0 : round(part / whole);
  }

  /** Six decimal places: enough to be lossless in practice, without float noise in the JSON. */
  private static double round(double v) {
    if (!Double.isFinite(v)) {
      return 0.0;
    }
    return Math.round(v * 1_000_000d) / 1_000_000d;
  }

  private static long longOf(Object o) {
    return o instanceof Number n ? n.longValue() : 0L;
  }

  private static double doubleOf(Object o) {
    return o instanceof Number n ? n.doubleValue() : 0.0;
  }
}
