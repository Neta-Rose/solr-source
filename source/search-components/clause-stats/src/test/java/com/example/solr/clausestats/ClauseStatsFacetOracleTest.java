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

import org.apache.solr.SolrTestCaseJ4;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.BeforeClass;
import org.junit.Test;
import org.noggit.JSONUtil;
import org.noggit.ObjectBuilder;

import java.util.List;
import java.util.Map;

/**
 * The primary correctness gate for the whole component.
 *
 * For every tagged clause, {@code docCount} must <b>exactly</b> equal the count from an equivalent
 * {@code json.facet} query facet over the same base query. The facet API is the trusted oracle; the
 * tap is what is under test.
 *
 * This one comparison catches, silently and otherwise undetectably:
 *   - the block-max pruning hazard -- counts would come back low
 *   - the bulk BooleanScorer path -- exercised by the 300-clause cases
 *   - a ScorerSupplier / bulkScorer delegation mistake -- accumulator empty
 *   - Weight.count() or isCacheable() letting the scorer never be constructed
 */
public class ClauseStatsFacetOracleTest extends SolrTestCaseJ4 {

  private static final int CORPUS = 2_000;

  @BeforeClass
  public static void beforeClass() throws Exception {
    initCore("solrconfig.xml", "schema.xml", getFile("solr"));
    index();
  }

  /**
   * A corpus whose per-clause counts are analytically known, so a failure can be read directly
   * rather than only observed as a disagreement between two mechanisms.
   *
   * content:alpha    -> every 2nd doc   = 1000
   * content:beta     -> every 3rd doc   =  667
   * content:gamma    -> every 5th doc   =  400
   * content:nomatch  -> never           =    0
   * content:always   -> every doc       = 2000
   * category:cat0..4 -> every 5th doc   =  400 each
   */
  private static void index() {
    for (int i = 0; i < CORPUS; i++) {
      StringBuilder content = new StringBuilder("always");
      if (i % 2 == 0) {
        content.append(" alpha");
      }
      if (i % 3 == 0) {
        content.append(" beta");
      }
      if (i % 5 == 0) {
        content.append(" gamma");
      }
      assertU(
          adoc(
              "id", String.valueOf(i),
              "content", content.toString(),
              "title", "doc " + i,
              "category", "cat" + (i % 5),
              "num", String.valueOf(i)));
      if (i % 500 == 0) {
        assertU(commit());
      }
    }
    assertU(commit());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> parse(String json) throws Exception {
    return (Map<String, Object>) ObjectBuilder.fromJSON(json);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> section(Map<String, Object> rsp, String key) {
    return (Map<String, Object>) rsp.get(key);
  }

  /** docCount reported by the tap for one tag. */
  @SuppressWarnings("unchecked")
  private static long tapCount(Map<String, Object> rsp, String tag) {
    Map<String, Object> tags = section(section(rsp, "clauseStats"), "tags");
    assertNotNull("no clauseStats entry for tag " + tag + " in " + tags, tags.get(tag));
    return ((Number) ((Map<String, Object>) tags.get(tag)).get("docCount")).longValue();
  }

  /**
   * Runs one query twice: once instrumented, once with an equivalent {@code json.facet} query facet
   * per clause, and returns both so the caller can compare them.
   */
  private void assertTapMatchesFacets(
      ModifiableSolrParams base, Map<String, String> clauseQueries, String... extra)
      throws Exception {

    ModifiableSolrParams tapParams = new ModifiableSolrParams(base);
    tapParams.set("clauseStats", "true");
    for (int i = 0; i < extra.length; i += 2) {
      tapParams.set(extra[i], extra[i + 1]);
    }
    Map<String, Object> tapRsp = parse(JQ(req(tapParams)));

    // The oracle: one query facet per clause, over the identical base query.
    StringBuilder facet = new StringBuilder("{");
    boolean first = true;
    for (Map.Entry<String, String> e : clauseQueries.entrySet()) {
      if (!first) {
        facet.append(',');
      }
      first = false;
      facet
          .append(JSONUtil.toJSON(e.getKey()))
          .append(":{type:query,q:")
          .append(JSONUtil.toJSON(e.getValue()))
          .append("}");
    }
    facet.append("}");

    ModifiableSolrParams facetParams = new ModifiableSolrParams(base);
    facetParams.set("json.facet", facet.toString());
    Map<String, Object> facetRsp = parse(JQ(req(facetParams)));
    Map<String, Object> facets = section(facetRsp, "facets");

    for (String tag : clauseQueries.keySet()) {
      long oracle = ((Number) section(facets, tag).get("count")).longValue();
      long tapped = tapCount(tapRsp, tag);
      assertEquals(
          "tag '" + tag + "' disagreed with the facet oracle (params: " + tapParams + ")",
          oracle,
          tapped);
    }
  }

  /** The base three-clause disjunction, at rows settings that exercise rows=0 and the paging cases. */
  @Test
  public void testThreeClausesAcrossRowsSettings() throws Exception {
    for (String rows : new String[] {"0", "10", "1000"}) {
      ModifiableSolrParams p =
          params(
              "q", "{!bool cache=false should=$c1 should=$c2 should=$c3}",
              "c1", "{!tap tag=alpha v=$q1}",
              "q1", "content:alpha",
              "c2", "{!tap tag=beta v=$q2}",
              "q2", "content:beta",
              "c3", "{!tap tag=gamma v=$q3}",
              "q3", "content:gamma",
              "rows", rows);
      assertTapMatchesFacets(
          p, Map.of("alpha", "content:alpha", "beta", "content:beta", "gamma", "content:gamma"));
    }
  }

  /** Analytic ground truth, independent of the facet oracle -- both could share a misreading. */
  @Test
  public void testCountsMatchAnalyticGroundTruth() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2 should=$c3}",
            "c1", "{!tap tag=alpha v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=beta v=$q2}",
            "q2", "content:beta",
            "c3", "{!tap tag=gamma v=$q3}",
            "q3", "content:gamma",
            "rows", "10",
            "clauseStats", "true");
    Map<String, Object> rsp = parse(JQ(req(p)));

    assertEquals(CORPUS / 2, tapCount(rsp, "alpha"));
    assertEquals((CORPUS + 2) / 3, tapCount(rsp, "beta"));
    assertEquals(CORPUS / 5, tapCount(rsp, "gamma"));
  }

  /** A clause matching nothing, and one matching everything. */
  @Test
  public void testZeroMatchAndAllMatchClauses() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=none v=$q1}",
            "q1", "content:nomatchatall",
            "c2", "{!tap tag=all v=$q2}",
            "q2", "content:always",
            "rows", "10");
    assertTapMatchesFacets(
        p, Map.of("none", "content:nomatchatall", "all", "content:always"));

    Map<String, Object> rsp = parse(JQ(req(new ModifiableSolrParams(p).set("clauseStats", "true"))));
    assertEquals(0L, tapCount(rsp, "none"));
    assertEquals((long) CORPUS, tapCount(rsp, "all"));
  }

  /** Mixed clause types: term, phrase, range, nested boolean. */
  @Test
  public void testMixedClauseTypes() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2 should=$c3 should=$c4}",
            "c1", "{!tap tag=term v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=phrase v=$q2}",
            "q2", "title:\"doc 42\"",
            "c3", "{!tap tag=range v=$q3}",
            "q3", "num:[0 TO 499]",
            "c4", "{!tap tag=nested v=$q4}",
            "q4", "(content:beta AND content:gamma)",
            "rows", "10");
    assertTapMatchesFacets(
        p,
        Map.of(
            "term", "content:alpha",
            "phrase", "title:\"doc 42\"",
            "range", "num:[0 TO 499]",
            "nested", "(content:beta AND content:gamma)"));
  }

  /** Boosted clauses must not change what is counted, only what is scored. */
  @Test
  public void testBoostedClauses() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=boosted v=$q1}",
            "q1", "content:alpha^10",
            "c2", "{!tap tag=plain v=$q2}",
            "q2", "content:beta",
            "rows", "10");
    assertTapMatchesFacets(p, Map.of("boosted", "content:alpha^10", "plain", "content:beta"));
  }

  /** collect=count must count exactly what collect=score counts. */
  @Test
  public void testCountAndScoreModesAgree() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=alpha collect=count v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=beta collect=score v=$q2}",
            "q2", "content:beta",
            "rows", "10");
    assertTapMatchesFacets(p, Map.of("alpha", "content:alpha", "beta", "content:beta"));

    Map<String, Object> rsp = parse(JQ(req(new ModifiableSolrParams(p).set("clauseStats", "true"))));
    @SuppressWarnings("unchecked")
    Map<String, Object> tags = section(section(rsp, "clauseStats"), "tags");
    @SuppressWarnings("unchecked")
    Map<String, Object> alpha = (Map<String, Object>) tags.get("alpha");
    assertEquals("count", alpha.get("collected"));
    assertNull("count-only clause must carry no score fields", alpha.get("scoreSum"));
    @SuppressWarnings("unchecked")
    Map<String, Object> beta = (Map<String, Object>) tags.get("beta");
    assertEquals("score", beta.get("collected"));
    assertNotNull(beta.get("scoreSum"));
  }

  /** 50 and 300 clauses; 300 pushes Lucene onto the bulk BooleanScorer path. */
  @Test
  public void testManyClausesForcesTheBulkScorerPath() throws Exception {
    for (int clauses : new int[] {50, 300}) {
      ModifiableSolrParams p = new ModifiableSolrParams();
      StringBuilder q = new StringBuilder("{!bool cache=false");
      java.util.Map<String, String> oracle = new java.util.LinkedHashMap<>();
      for (int i = 0; i < clauses; i++) {
        String tag = "c" + i;
        // Cycle over terms with known, differing selectivities.
        String inner = "content:" + new String[] {"alpha", "beta", "gamma", "always"}[i % 4];
        q.append(" should=$s").append(i);
        p.set("s" + i, "{!tap tag=" + tag + " v=$v" + i + "}");
        p.set("v" + i, inner);
        oracle.put(tag, inner);
      }
      q.append("}");
      p.set("q", q.toString());
      p.set("rows", "10");
      assertTapMatchesFacets(p, oracle);
    }
  }

  /**
   * A pure field sort reports nothing, with a warning, rather than counts inflated by {@code rows}.
   *
   * Under a field sort Solr collects without scores and then makes a second pass to fill in the
   * score of each returned document. Every returned document would therefore enter {@code score()}
   * twice, and {@code LeafAccum.lastDoc} only dedupes consecutive calls inside one traversal.
   * Measured, before the mitigation: content:beta's true count of 667 came back as 677 at rows=10
   * and 1334 at rows=1000 -- inflation of exactly {@code min(rows, matches)}.
   *
   * So the component declines to force scores in this shape, the clause takes the non-scoring
   * path, and the response says so. Wrong-by-a-plausible-margin is the failure mode this whole
   * design exists to prevent; silence with a reason is the better answer.
   *
   * Delete the isPureFieldSort guard in ClauseStatsComponent.prepare and this goes red.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void testPureFieldSortDeclinesRatherThanOvercounting() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1}",
            "c1", "{!tap tag=beta v=$q1}",
            "q1", "content:beta",
            "sort", "num asc",
            "rows", "10",
            "clauseStats", "true");

    Map<String, Object> stats = section(parse(JQ(req(p))), "clauseStats");
    Map<String, Object> tags = section(stats, "tags");
    List<String> warnings = (List<String>) stats.get("warnings");

    assertTrue(
        "a pure field sort must not report an inflated count, got: " + tags, tags.isEmpty());
    assertTrue(
        "the reason must be stated, got: " + warnings,
        warnings.contains("tag_in_non_scoring_context:beta"));
  }

  /** Sorting by score is the normal path and stays exact. */
  @Test
  public void testSortByScoreCountsExactly() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=alpha v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=beta v=$q2}",
            "q2", "content:beta",
            "sort", "score desc",
            "rows", "10");
    assertTapMatchesFacets(p, Map.of("alpha", "content:alpha", "beta", "content:beta"));
  }

  /** A filter query narrows the base set; the tap must count within it, not around it. */
  @Test
  public void testWithFilterQuery() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=alpha v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=beta v=$q2}",
            "q2", "content:beta",
            "fq", "category:cat0",
            "rows", "10");
    assertTapMatchesFacets(p, Map.of("alpha", "content:alpha", "beta", "content:beta"));
  }

  /**
   * The accumulator is per-request: repeats must report the same count, never a growing one.
   *
   * Uses {@code cache=false} so the query genuinely re-executes each time; the cached case is
   * {@link #testQueryResultCacheHitIsReportedNotFabricated} below.
   */
  @Test
  public void testRepeatedRequestsDoNotAccumulate() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1}",
            "c1", "{!tap tag=alpha v=$q1}",
            "q1", "content:alpha",
            "rows", "10",
            "clauseStats", "true");
    long first = tapCount(parse(JQ(req(p))), "alpha");
    long second = tapCount(parse(JQ(req(p))), "alpha");
    long third = tapCount(parse(JQ(req(p))), "alpha");
    assertEquals(CORPUS / 2, first);
    assertEquals("a second identical request must report the same count", first, second);
    assertEquals(first, third);
  }

  /**
   * The named test for the queryResultCache hazard {@code isCacheable=false} cannot reach.
   *
   * Solr's queryResultCache sits above Lucene's, so {@code Weight.isCacheable=false} cannot stop it:
   * on a repeat the query never executes and the accumulator is legitimately empty. The contract is
   * that this is <em>reported</em> -- empty tags plus a warning -- and never fabricated as a set of
   * zeros, which would be indistinguishable from "this clause genuinely matched nothing".
   *
   * Delete the warning from ClauseStatsMerger.toNamedList and this goes red.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void testQueryResultCacheHitIsReportedNotFabricated() throws Exception {
    // A query unique to this test, so nothing else has primed the cache with it.
    ModifiableSolrParams p =
        params(
            "q", "{!bool should=$c1}",
            "c1", "{!tap tag=cachetest v=$q1}",
            "q1", "content:gamma AND category:cat0",
            "rows", "10",
            "clauseStats", "true");

    Map<String, Object> firstRsp = parse(JQ(req(p)));
    assertEquals(CORPUS / 5, tapCount(firstRsp, "cachetest"));

    // Second identical request: served from the queryResultCache, so nothing was scored.
    Map<String, Object> secondRsp = parse(JQ(req(p)));
    Map<String, Object> stats = section(secondRsp, "clauseStats");
    Map<String, Object> tags = section(stats, "tags");
    List<String> warnings = (List<String>) stats.get("warnings");

    assertTrue(
        "a cache hit must report no tags rather than fabricated zeros, got: " + tags,
        tags.isEmpty());
    assertTrue(
        "a cache hit over a non-empty result set must warn, got: " + warnings,
        warnings.contains(ClauseStatsMerger.W_NO_CLAUSES));
  }
}
