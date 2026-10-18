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
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.BeforeClass;
import org.junit.Test;
import org.noggit.ObjectBuilder;

import java.util.List;
import java.util.Map;

/** The {@code {!tap}} local-param parser. */
public class TapQParserTest extends SolrTestCaseJ4 {

  @BeforeClass
  public static void beforeClass() throws Exception {
    initCore("solrconfig.xml", "schema.xml", getFile("solr"));
    for (int i = 0; i < 30; i++) {
      assertU(
          adoc(
              "id", String.valueOf(i),
              "content", i % 2 == 0 ? "alpha beta" : "gamma",
              "title", "doc " + i,
              "category", "cat" + (i % 3),
              "num", String.valueOf(i)));
    }
    assertU(commit());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> tags(String... params) throws Exception {
    Map<String, Object> rsp = (Map<String, Object>) ObjectBuilder.fromJSON(JQ(req(params)));
    return (Map<String, Object>) ((Map<String, Object>) rsp.get("clauseStats")).get("tags");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> tag(Map<String, Object> tags, String name) {
    return (Map<String, Object>) tags.get(name);
  }

  /** The v=$ref form is what the production query generator emits, so it is tested explicitly. */
  @Test
  public void testVVariableDereference() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1}",
            "c1", "{!tap tag=alpha v=$inner}",
            "inner", "content:alpha",
            "clauseStats", "true",
            "rows", "0");
    assertEquals(15L, ((Number) tag(tags, "alpha").get("docCount")).longValue());
  }

  /** The inline form, where the query is the trailing text rather than a $ref. */
  @Test
  public void testInlineQueryText() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1}",
            "c1", "{!tap tag=alpha}content:alpha",
            "clauseStats", "true",
            "rows", "0");
    assertEquals(15L, ((Number) tag(tags, "alpha").get("docCount")).longValue());
  }

  /**
   * The JSON query DSL form, which is what the requests under {@code examples/} use: the clause is
   * a plain object rather than a local-param string, with {@code query} carrying the inner query.
   */
  @Test
  public void testJsonQueryDslForm() throws Exception {
    Map<String, Object> tags =
        tags(
            "json",
            "{ \"query\": { \"bool\": { \"should\": ["
                + " { \"tap\": { \"tag\": \"content.phrase\","
                + "             \"query\": \"content:\\\"alpha beta\\\"\" } },"
                + " { \"tap\": { \"tag\": \"content.terms\", \"collect\": \"count\","
                + "             \"query\": \"content:(alpha OR gamma)\" } }"
                + "] } } }",
            "clauseStats", "true",
            "clauseStats.collect", "score",
            "rows", "0");

    assertEquals(15L, ((Number) tag(tags, "content.phrase").get("docCount")).longValue());
    assertEquals("score", tag(tags, "content.phrase").get("collected"));
    // The per-clause collect override travels through the DSL as an ordinary key.
    assertEquals("count", tag(tags, "content.terms").get("collected"));
    assertNull(tag(tags, "content.terms").get("scoreSum"));
  }

  /** The same, nested one bool deep, as in examples/2-nested-bool.json. */
  @Test
  public void testJsonQueryDslNestedBool() throws Exception {
    Map<String, Object> tags =
        tags(
            "json",
            "{ \"query\": { \"bool\": { \"should\": ["
                + " { \"bool\": { \"should\": ["
                + "     { \"tap\": { \"tag\": \"content.terms.common\", \"query\": \"content:alpha\" } }"
                + " ] } },"
                + " { \"bool\": {"
                + "     \"must\":   [ { \"tap\": { \"tag\": \"recency.window\","
                + "                                \"query\": \"num:[0 TO 9999]\" } } ],"
                + "     \"should\": [ { \"tap\": { \"tag\": \"recency.boost\","
                + "                                \"query\": \"category:cat0\" } } ] } }"
                + "] } } }",
            "clauseStats", "true",
            "clauseStats.collect", "score",
            "rows", "0");

    assertEquals(15L, ((Number) tag(tags, "content.terms.common").get("docCount")).longValue());
    assertEquals(30L, ((Number) tag(tags, "recency.window").get("docCount")).longValue());
    assertEquals(10L, ((Number) tag(tags, "recency.boost").get("docCount")).longValue());
  }

  /** defType selects the parser used for the inner query. */
  @Test
  public void testDefTypeOverride() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1}",
            "c1", "{!tap tag=viaDismax defType=dismax qf=content v=$inner}",
            "inner", "alpha",
            "clauseStats", "true",
            "rows", "0");
    assertEquals(15L, ((Number) tag(tags, "viaDismax").get("docCount")).longValue());
  }

  /** A per-clause collect override beats the request-level default. */
  @Test
  public void testPerClauseCollectOverride() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=cheap collect=count v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=full v=$q2}",
            "q2", "content:gamma",
            "clauseStats", "true",
            "clauseStats.collect", "score",
            "rows", "0");

    assertEquals("count", tag(tags, "cheap").get("collected"));
    assertNull(tag(tags, "cheap").get("scoreSum"));
    assertEquals("score", tag(tags, "full").get("collected"));
    assertNotNull(tag(tags, "full").get("scoreSum"));
  }

  /** And the request-level default applies where there is no override. */
  @Test
  public void testRequestLevelCollectDefault() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1}",
            "c1", "{!tap tag=t v=$q1}",
            "q1", "content:alpha",
            "clauseStats", "true",
            "clauseStats.collect", "count",
            "rows", "0");
    assertEquals("count", tag(tags, "t").get("collected"));
  }

  // ------------------------------------------------------------------------------ 400s

  /** A missing tag is a 400 -- never a silent default, which would merge unrelated clauses. */
  @Test
  public void testMissingTagIsBadRequest() {
    assertQEx(
        "a {!tap} without a tag must be rejected",
        req("q", "{!bool should=$c1}", "c1", "{!tap v=$q1}", "q1", "content:alpha"),
        SolrException.ErrorCode.BAD_REQUEST);
  }

  @Test
  public void testMalformedTagIsBadRequest() {
    // Quoted, so the whole illegal value reaches validation rather than the local-param parser
    // stopping at the space and handing us a legal "has".
    for (String bad : new String[] {"'has space'", "'has/slash'", "'has:colon'"}) {
      assertQEx(
          "a tag with illegal characters must be rejected: " + bad,
          req(
              "q", "{!bool should=$c1}",
              "c1", "{!tap tag=" + bad + " v=$q1}",
              "q1", "content:alpha"),
          SolrException.ErrorCode.BAD_REQUEST);
    }
  }

  @Test
  public void testMalformedCollectIsBadRequest() {
    assertQEx(
        "an unknown collect mode must be rejected",
        req(
            "q", "{!bool should=$c1}",
            "c1", "{!tap tag=t collect=bogus v=$q1}",
            "q1", "content:alpha"),
        SolrException.ErrorCode.BAD_REQUEST);
  }

  /** Validation happens even with clauseStats off, so a typo fails the same way in every env. */
  @Test
  public void testTagIsValidatedEvenWhenClauseStatsIsOff() {
    assertQEx(
        "tag validation must not depend on the feature being enabled",
        req(
            "q", "{!bool should=$c1}",
            "c1", "{!tap v=$q1}",
            "q1", "content:alpha",
            "clauseStats", "false"),
        SolrException.ErrorCode.BAD_REQUEST);
  }

  @Test
  public void testInvalidSampleRateIsBadRequest() {
    for (String bad : new String[] {"0", "-0.5", "1.5"}) {
      assertQEx(
          "sample " + bad + " must be rejected",
          req(
              "q", "{!bool should=$c1}",
              "c1", "{!tap tag=t v=$q1}",
              "q1", "content:alpha",
              "clauseStats", "true",
              "clauseStats.sample", bad),
          SolrException.ErrorCode.BAD_REQUEST);
    }
  }

  // ------------------------------------------------------------------- tag selection

  /**
   * A tag excluded by {@code clauseStats.tags} is not instrumented at all.
   *
   * Asserted behaviourally here -- the excluded tag simply has no entry. The instance-level
   * {@code assertSame} that proves it is the inner Weight by identity is in
   * {@link TapQueryTest#testIdentityPassThroughWhenClauseStatsAbsent} and
   * {@link ClauseStatsInvariantTest#testExcludedTagReturnsInnerWeightByIdentity}.
   */
  @Test
  public void testExcludedTagsAreNotInstrumented() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1 should=$c2 should=$c3}",
            "c1", "{!tap tag=content.phrase v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=content.terms v=$q2}",
            "q2", "content:beta",
            "c3", "{!tap tag=recency v=$q3}",
            "q3", "content:gamma",
            "clauseStats", "true",
            "clauseStats.tags", "content.*",
            "rows", "0");

    assertNotNull(tags.get("content.phrase"));
    assertNotNull(tags.get("content.terms"));
    assertNull("recency is outside content.* and must not appear", tags.get("recency"));
  }

  /** The subtree form selects the bare node too. */
  @Test
  public void testSubtreeSelectionIncludesTheBareNode() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=content v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=content.terms v=$q2}",
            "q2", "content:beta",
            "clauseStats", "true",
            "clauseStats.tags", "content.**",
            "rows", "0");
    assertNotNull(tags.get("content"));
    assertNotNull(tags.get("content.terms"));
  }

  /** Several clauses sharing one tag aggregate into it, rather than colliding. */
  @Test
  public void testRepeatedTagAggregates() throws Exception {
    Map<String, Object> tags =
        tags(
            "q", "{!bool cache=false should=$c1 should=$c2}",
            "c1", "{!tap tag=shared v=$q1}",
            "q1", "content:alpha",
            "c2", "{!tap tag=shared v=$q2}",
            "q2", "content:gamma",
            "clauseStats", "true",
            "rows", "0");
    // 15 alpha + 15 gamma, disjoint, both tapped under the one tag.
    assertEquals(30L, ((Number) tag(tags, "shared").get("docCount")).longValue());
  }

  /** A tag used inside an fq is reported as such, not silently counted a different way. */
  @Test
  @SuppressWarnings("unchecked")
  public void testTagInsideFilterQueryWarns() throws Exception {
    Map<String, Object> rsp =
        (Map<String, Object>)
            ObjectBuilder.fromJSON(
                JQ(
                    req(
                        "q", "*:*",
                        "fq", "{!tap tag=filtered}content:alpha",
                        "clauseStats", "true",
                        "rows", "0")));
    Map<String, Object> stats = (Map<String, Object>) rsp.get("clauseStats");
    List<String> warnings = (List<String>) stats.get("warnings");
    assertTrue(
        "an fq clause must report the non-scoring context, got: " + warnings,
        warnings.contains("tag_in_non_scoring_context:filtered"));
    assertTrue(((Map<String, Object>) stats.get("tags")).isEmpty());
  }

  /** With the feature off there is no clauseStats section at all. */
  @Test
  @SuppressWarnings("unchecked")
  public void testNoSectionWhenDisabled() throws Exception {
    Map<String, Object> rsp =
        (Map<String, Object>)
            ObjectBuilder.fromJSON(
                JQ(
                    req(
                        "q", "{!bool should=$c1}",
                        "c1", "{!tap tag=t v=$q1}",
                        "q1", "content:alpha",
                        "rows", "0")));
    assertNull("clauseStats must be absent unless requested", rsp.get("clauseStats"));
  }

  /** The worked example from README.md must parse and produce the documented response shape. */
  @Test
  @SuppressWarnings("unchecked")
  public void testReadmeWorkedExample() throws Exception {
    ModifiableSolrParams p =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2 should=$c3}",
            "c1", "{!tap tag=content.phrase v=$p1}",
            "p1", "content:\"alpha beta\"",
            "c2", "{!tap tag=content.terms collect=count v=$p2}",
            "p2", "content:(alpha OR beta OR gamma)",
            "c3", "{!tap tag=recency v=$p3}",
            "p3", "num:[0 TO 10]",
            "rows", "10",
            "clauseStats", "true",
            "clauseStats.tags", "content.**,recency");

    Map<String, Object> rsp = (Map<String, Object>) ObjectBuilder.fromJSON(JQ(req(p)));
    Map<String, Object> stats = (Map<String, Object>) rsp.get("clauseStats");
    Map<String, Object> tags = (Map<String, Object>) stats.get("tags");

    // content.terms was requested with collect=count, so it carries no score fields.
    assertEquals("count", tag(tags, "content.terms").get("collected"));
    assertNull(tag(tags, "content.terms").get("scoreSum"));
    assertEquals("score", tag(tags, "content.phrase").get("collected"));
    assertNotNull(tag(tags, "content.phrase").get("scoreSum"));

    // Every tag carries the common fields regardless of collect mode.
    for (String t : new String[] {"content.phrase", "content.terms", "recency"}) {
      assertNotNull(t, tag(tags, t).get("docCount"));
      assertNotNull(t, tag(tags, t).get("docShare"));
      assertEquals("score", tag(tags, t).get("basis"));
    }

    // The dotted rollup groups the two content clauses and omits the flat one.
    Map<String, Object> rollup = (Map<String, Object>) stats.get("rollup");
    assertNotNull(rollup.get("content"));
    assertNotNull(((Map<String, Object>) rollup.get("content")).get("docCountSum"));
    assertNull(rollup.get("recency"));

    Map<String, Object> totals = (Map<String, Object>) stats.get("totals");
    assertEquals(1, ((Number) totals.get("shards")).intValue());
    assertEquals(Boolean.TRUE, totals.get("exact"));
    assertEquals(Boolean.FALSE, totals.get("sampled"));
  }
}
