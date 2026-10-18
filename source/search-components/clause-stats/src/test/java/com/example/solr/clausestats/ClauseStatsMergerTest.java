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
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;

import java.util.List;

/**
 * The merge and derivation logic, tested against hand-built inputs.
 *
 * No running core, no index -- the merger takes and returns {@link NamedList} so the whole
 * derivation table is testable directly.
 */
public class ClauseStatsMergerTest extends LuceneTestCase {

  private static ClauseStatsConfig config(String... kv) {
    ModifiableSolrParams p = new ModifiableSolrParams();
    p.set(ClauseStatsConfig.ENABLE, "true");
    for (int i = 0; i < kv.length; i += 2) {
      p.set(kv[i], kv[i + 1]);
    }
    return ClauseStatsConfig.parse(p);
  }

  /** Builds one shard payload in the exact shape {@code ClauseStats.toShardNamedList} emits. */
  private static NamedList<Object> shard(long matchedDocs, Tag... tags) {
    NamedList<Object> out = new SimpleOrderedMap<>();
    NamedList<Object> totals = new SimpleOrderedMap<>();
    totals.add("matchedDocs", matchedDocs);
    totals.add("exact", true);
    totals.add("sampleRate", 1.0f);
    out.add("totals", totals);

    NamedList<Object> tagList = new SimpleOrderedMap<>();
    for (Tag t : tags) {
      NamedList<Object> n = new SimpleOrderedMap<>();
      n.add("collected", t.collect.wireName());
      n.add("docCount", t.docCount);
      if (t.collect == CollectMode.SCORE) {
        n.add("scoreSum", t.scoreSum);
        n.add("scoreSumSq", t.scoreSumSq);
        n.add("scoreMax", t.scoreMax);
      }
      tagList.add(t.name, n);
    }
    out.add("tags", tagList);
    out.add("warnings", List.of());
    return out;
  }

  private record Tag(
      String name, CollectMode collect, long docCount, double scoreSum, double scoreSumSq,
      float scoreMax) {
    static Tag score(String n, long c, double sum, double sumSq, float max) {
      return new Tag(n, CollectMode.SCORE, c, sum, sumSq, max);
    }

    static Tag count(String n, long c) {
      return new Tag(n, CollectMode.COUNT, c, 0, 0, 0);
    }
  }

  @SuppressWarnings("unchecked")
  private static NamedList<Object> tag(NamedList<Object> out, String name) {
    return (NamedList<Object>) ((NamedList<Object>) out.get("tags")).get(name);
  }

  @SuppressWarnings("unchecked")
  private static NamedList<Object> totals(NamedList<Object> out) {
    return (NamedList<Object>) out.get("totals");
  }

  @SuppressWarnings("unchecked")
  private static List<String> warnings(NamedList<Object> out) {
    return (List<String>) out.get("warnings");
  }

  // ---------------------------------------------------------------- additive counts and shares

  public void testCountsAreAdditiveAcrossShards() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("shard1", shard(100, Tag.score("recency", 40, 80.0, 200.0, 4f)));
    m.accept("shard2", shard(150, Tag.score("recency", 60, 120.0, 300.0, 5f)));

    NamedList<Object> out = m.toNamedList();
    assertEquals(250L, totals(out).get("matchedDocs"));
    assertEquals(2, totals(out).get("shards"));
    assertEquals(100L, tag(out, "recency").get("docCount"));
    assertEquals(200.0, (Double) tag(out, "recency").get("scoreSum"), 1e-9);
    // scoreMax is a max across shards, never a sum.
    assertEquals(5f, (Float) tag(out, "recency").get("scoreMax"), 1e-6);
  }

  /** Shares deliberately sum to more than 1.0, because a document can match several clauses. */
  public void testDocSharesExceedOneWhenClausesOverlap() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept(
        "s1",
        shard(
            1000,
            Tag.score("a", 700, 700, 700, 1f),
            Tag.score("b", 600, 600, 600, 1f)));

    NamedList<Object> out = m.toNamedList();
    double shareA = (Double) tag(out, "a").get("docShare");
    double shareB = (Double) tag(out, "b").get("docShare");
    assertEquals(0.7, shareA, 1e-9);
    assertEquals(0.6, shareB, 1e-9);
    assertTrue("overlapping clauses must be able to exceed 1.0", shareA + shareB > 1.0);
  }

  public void testScoreSharesAreRelativeToTotalTappedScore() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept(
        "s1",
        shard(100, Tag.score("a", 50, 300.0, 2000.0, 9f), Tag.score("b", 50, 100.0, 400.0, 4f)));

    NamedList<Object> out = m.toNamedList();
    assertEquals(400.0, (Double) totals(out).get("scoreSum"), 1e-9);
    assertEquals(0.75, (Double) tag(out, "a").get("scoreShare"), 1e-9);
    assertEquals(0.25, (Double) tag(out, "b").get("scoreShare"), 1e-9);
  }

  // ------------------------------------------------------------------------- mean and stddev

  public void testMeanAndStddevFromRunningSums() {
    // Scores 2,4,4,4,5,5,7,9: n=8, sum=40, sumSq=232, mean=5, population stddev=2.
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(8, Tag.score("t", 8, 40.0, 232.0, 9f)));

    NamedList<Object> out = m.toNamedList();
    assertEquals(5.0, (Double) tag(out, "t").get("scoreMean"), 1e-9);
    assertEquals(2.0, (Double) tag(out, "t").get("scoreStddev"), 1e-9);
  }

  /** Float cancellation can drive the variance slightly negative; it must clamp, not produce NaN. */
  public void testStddevClampsInsteadOfReturningNaN() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    // Every score identical => variance exactly 0, the case most prone to cancellation.
    m.accept("s1", shard(4, Tag.score("t", 4, 8.0, 16.0, 2f)));
    double stddev = (Double) tag(m.toNamedList(), "t").get("scoreStddev");
    assertFalse(Double.isNaN(stddev));
    assertEquals(0.0, stddev, 1e-9);
  }

  public void testZeroDocCountDoesNotDivideByZero() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(100, Tag.score("empty", 0, 0, 0, 0f)));
    NamedList<Object> out = m.toNamedList();
    assertEquals(0L, tag(out, "empty").get("docCount"));
    assertEquals(0.0, (Double) tag(out, "empty").get("docShare"), 1e-9);
    assertEquals(0.0, (Double) tag(out, "empty").get("scoreMean"), 1e-9);
  }

  // ------------------------------------------------------------------------------- sampling

  /** Sums are extrapolated by 1/rate; scoreMax is not, because extrapolating a max is absurd. */
  public void testSamplingExtrapolatesSumsButNotMax() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(ClauseStatsConfig.SAMPLE, "0.1"), true);
    m.accept("s1", shard(1000, Tag.score("t", 50, 250.0, 1500.0, 12.5f)));

    NamedList<Object> out = m.toNamedList();
    assertTrue((Boolean) totals(out).get("sampled"));
    assertEquals(500L, tag(out, "t").get("docCount"));
    assertEquals(2500.0, (Double) tag(out, "t").get("scoreSum"), 1e-6);
    assertEquals("scoreMax must NOT be extrapolated", 12.5f,
        (Float) tag(out, "t").get("scoreMax"), 1e-6);
  }

  /** Mean and stddev come from ratios, so they must be identical sampled or not. */
  public void testMeanAndStddevAreExtrapolationInvariant() {
    ClauseStatsMerger unsampled = new ClauseStatsMerger(config(), true);
    unsampled.accept("s1", shard(80, Tag.score("t", 8, 40.0, 232.0, 9f)));
    NamedList<Object> exact = unsampled.toNamedList();

    ClauseStatsMerger sampled = new ClauseStatsMerger(config(ClauseStatsConfig.SAMPLE, "0.1"), true);
    sampled.accept("s1", shard(80, Tag.score("t", 8, 40.0, 232.0, 9f)));
    NamedList<Object> out = sampled.toNamedList();

    assertEquals(tag(exact, "t").get("scoreMean"), tag(out, "t").get("scoreMean"));
    assertEquals(tag(exact, "t").get("scoreStddev"), tag(out, "t").get("scoreStddev"));
  }

  /** Shares are ratios of raw counts, so sampling cancels out of them too. */
  public void testSharesAreUnaffectedBySampling() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(ClauseStatsConfig.SAMPLE, "0.05"), true);
    m.accept("s1", shard(1000, Tag.score("a", 30, 60, 120, 4f), Tag.score("b", 10, 20, 40, 4f)));
    NamedList<Object> out = m.toNamedList();
    assertEquals(0.75, (Double) tag(out, "a").get("scoreShare"), 1e-9);
    assertEquals(0.25, (Double) tag(out, "b").get("scoreShare"), 1e-9);
  }

  // --------------------------------------------------------------------------------- rollup

  public void testDottedPrefixRollup() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept(
        "s1",
        shard(
            1000,
            Tag.score("content.phrase", 400, 800.0, 1600.0, 8f),
            Tag.score("content.terms", 300, 600.0, 1200.0, 6f),
            Tag.score("recency", 200, 400.0, 800.0, 4f)));

    @SuppressWarnings("unchecked")
    NamedList<Object> rollup = (NamedList<Object>) m.toNamedList().get("rollup");
    @SuppressWarnings("unchecked")
    NamedList<Object> content = (NamedList<Object>) rollup.get("content");

    // docCountSum, not docCount: a document matching both children contributes twice.
    assertEquals(700L, content.get("docCountSum"));
    assertEquals(1400.0, (Double) content.get("scoreSum"), 1e-9);
    // A flat tag generates no rollup entry.
    assertNull("flat tags must not appear in rollup", rollup.get("recency"));
  }

  /** A tag equal to a prefix rolls into it, matching {@code content.**} subtree semantics. */
  public void testBareNodeRollsIntoItsOwnPrefix() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept(
        "s1",
        shard(100, Tag.score("content", 10, 10, 10, 1f), Tag.score("content.phrase", 20, 20, 20,
            1f)));

    @SuppressWarnings("unchecked")
    NamedList<Object> rollup = (NamedList<Object>) m.toNamedList().get("rollup");
    @SuppressWarnings("unchecked")
    NamedList<Object> content = (NamedList<Object>) rollup.get("content");
    assertEquals(30L, content.get("docCountSum"));
  }

  public void testNestedPrefixesEachGetAnEntry() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(100, Tag.score("a.b.c", 10, 10, 10, 1f)));

    @SuppressWarnings("unchecked")
    NamedList<Object> rollup = (NamedList<Object>) m.toNamedList().get("rollup");
    assertNotNull(rollup.get("a"));
    assertNotNull(rollup.get("a.b"));
    assertNull("the leaf itself is not a rollup key", rollup.get("a.b.c"));
  }

  public void testRollupCanBeDisabled() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(ClauseStatsConfig.ROLLUP, "false"), true);
    m.accept("s1", shard(100, Tag.score("content.phrase", 10, 10, 10, 1f)));
    assertNull(m.toNamedList().get("rollup"));
  }

  // -------------------------------------------------------------------------- cross-shard hazards

  /** Without global term stats, cross-shard scores are on different scales. */
  public void testMultiShardWithoutGlobalStatsDropsAllScoreFields() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), false);
    m.accept("s1", shard(100, Tag.score("t", 40, 80, 200, 4f)));
    m.accept("s2", shard(100, Tag.score("t", 40, 80, 200, 4f)));

    NamedList<Object> out = m.toNamedList();
    assertTrue(warnings(out).contains(ClauseStatsMerger.W_SCORES_NOT_COMPARABLE));
    assertNull(tag(out, "t").get("scoreSum"));
    assertNull(tag(out, "t").get("scoreShare"));
    assertNull(tag(out, "t").get("scoreMax"));
    assertNull(tag(out, "t").get("scoreMean"));
    assertNull(tag(out, "t").get("scoreStddev"));
    assertNull(totals(out).get("scoreSum"));
    // docCount is always additive and always survives.
    assertEquals(80L, tag(out, "t").get("docCount"));
  }

  public void testMultiShardWithGlobalStatsKeepsScoreFields() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(100, Tag.score("t", 40, 80, 200, 4f)));
    m.accept("s2", shard(100, Tag.score("t", 40, 80, 200, 4f)));

    NamedList<Object> out = m.toNamedList();
    assertFalse(warnings(out).contains(ClauseStatsMerger.W_SCORES_NOT_COMPARABLE));
    assertEquals(160.0, (Double) tag(out, "t").get("scoreSum"), 1e-9);
  }

  /** A single shard is always self-consistent, so scores survive without global stats. */
  public void testSingleShardKeepsScoresWithoutGlobalStats() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), false);
    m.accept("s1", shard(100, Tag.score("t", 40, 80, 200, 4f)));
    NamedList<Object> out = m.toNamedList();
    assertFalse(warnings(out).contains(ClauseStatsMerger.W_SCORES_NOT_COMPARABLE));
    assertNotNull(tag(out, "t").get("scoreSum"));
  }

  /** A duplicate shard response is a 500, never a silently doubled number. */
  public void testDuplicateShardIsRejected() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("shard1", shard(100, Tag.score("t", 40, 80, 200, 4f)));

    SolrException e =
        expectThrows(
            SolrException.class,
            () -> m.accept("shard1", shard(100, Tag.score("t", 40, 80, 200, 4f))));
    assertEquals(SolrException.ErrorCode.SERVER_ERROR.code, e.code());
    assertTrue(e.getMessage().contains("shard1"));
  }

  // ------------------------------------------------------------------------ mixed collect modes

  /** A tag collected as count on any shard reports count, not a partial score sum. */
  public void testMixedCollectModesReportCount() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(100, Tag.score("t", 40, 80, 200, 4f)));
    m.accept("s2", shard(100, Tag.count("t", 30)));

    NamedList<Object> out = m.toNamedList();
    assertEquals("count", tag(out, "t").get("collected"));
    assertEquals(70L, tag(out, "t").get("docCount"));
    assertNull("a partial score sum must not be reported as the total",
        tag(out, "t").get("scoreSum"));
  }

  public void testCountOnlyTagOmitsScoreFieldsButKeepsDocShare() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(1000, Tag.count("recency", 300)));

    NamedList<Object> out = m.toNamedList();
    assertEquals("count", tag(out, "recency").get("collected"));
    assertEquals("score", tag(out, "recency").get("basis"));
    assertEquals(300L, tag(out, "recency").get("docCount"));
    assertEquals(0.3, (Double) tag(out, "recency").get("docShare"), 1e-9);
    assertNull(tag(out, "recency").get("scoreSum"));
  }

  // --------------------------------------------------------------------------- warning codes

  /** Zero instrumented tags over a non-empty result set is called out, not shown as zeros. */
  public void testNoInstrumentedTagsOverNonEmptyResultWarns() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(500));

    NamedList<Object> out = m.toNamedList();
    assertTrue(warnings(out).contains(ClauseStatsMerger.W_NO_CLAUSES));
    assertEquals(0, ((NamedList<?>) out.get("tags")).size());
  }

  public void testEmptyResultSetDoesNotWarn() {
    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", shard(0));
    assertFalse(warnings(m.toNamedList()).contains(ClauseStatsMerger.W_NO_CLAUSES));
  }

  /** A shard reporting exact=false propagates the lower-bounds warning. */
  public void testInexactShardPropagatesLowerBoundsWarning() {
    NamedList<Object> raw = shard(100, Tag.score("t", 40, 80, 200, 4f));
    NamedList<Object> rawTotals = totals(raw);
    rawTotals.setVal(rawTotals.indexOf("exact", 0), false);

    ClauseStatsMerger m = new ClauseStatsMerger(config(ClauseStatsConfig.EXACT, "false"), true);
    m.accept("s1", raw);

    NamedList<Object> out = m.toNamedList();
    assertEquals(Boolean.FALSE, totals(out).get("exact"));
    assertTrue(warnings(out).contains(ClauseStatsMerger.W_LOWER_BOUNDS));
  }

  public void testShardWarningsArePropagatedAndDeduplicated() {
    NamedList<Object> a = shard(100, Tag.score("t", 10, 10, 10, 1f));
    a.setVal(a.indexOf("warnings", 0), List.of("tag_in_non_scoring_context:x"));
    NamedList<Object> b = shard(100, Tag.score("t", 10, 10, 10, 1f));
    b.setVal(b.indexOf("warnings", 0), List.of("tag_in_non_scoring_context:x"));

    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("s1", a);
    m.accept("s2", b);

    List<String> w = warnings(m.toNamedList());
    assertEquals(1, w.stream().filter(x -> x.equals("tag_in_non_scoring_context:x")).count());
  }

  // ------------------------------------------------------------------------ single-node identity

  /** The single-node path must produce the identical shape to a one-shard distributed merge. */
  public void testSingleProducesTheSameShapeAsADistributedMerge() {
    NamedList<Object> raw =
        shard(1000, Tag.score("content.phrase", 400, 800, 1600, 8f), Tag.count("recency", 300));

    NamedList<Object> viaSingle = ClauseStatsMerger.single(raw, config());

    ClauseStatsMerger m = new ClauseStatsMerger(config(), true);
    m.accept("__local__", raw);
    NamedList<Object> viaMerge = m.toNamedList();

    assertEquals(viaMerge.toString(), viaSingle.toString());
  }

  public void testSingleReportsOneShard() {
    NamedList<Object> out =
        ClauseStatsMerger.single(shard(10, Tag.score("t", 5, 5, 5, 1f)), config());
    assertEquals(1, totals(out).get("shards"));
    assertEquals(10L, totals(out).get("matchedDocs"));
  }
}
