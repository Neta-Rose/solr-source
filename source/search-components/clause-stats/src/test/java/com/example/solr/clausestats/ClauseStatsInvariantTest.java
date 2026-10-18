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

import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.Weight;
import org.apache.solr.SolrTestCaseJ4;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;
import org.junit.BeforeClass;
import org.junit.Test;
import org.noggit.ObjectBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The plugin is strictly observational: instrumenting a query must not change what it matches, how
 * it ranks, or what it scores.
 *
 * Anything it changes about matching, ranking or scores is a bug, and the only convincing evidence
 * is a full result list compared with and without it.
 */
public class ClauseStatsInvariantTest extends SolrTestCaseJ4 {

  private static final int CORPUS = 1_000;

  @BeforeClass
  public static void beforeClass() throws Exception {
    initCore("solrconfig.xml", "schema.xml", getFile("solr"));
    for (int i = 0; i < CORPUS; i++) {
      StringBuilder c = new StringBuilder("always");
      if (i % 2 == 0) {
        c.append(" alpha");
      }
      if (i % 3 == 0) {
        c.append(" beta");
      }
      if (i % 7 == 0) {
        c.append(" delta delta delta");
      }
      assertU(
          adoc(
              "id", String.valueOf(i),
              "content", c.toString(),
              "title", "doc " + i,
              "category", "cat" + (i % 5),
              "num", String.valueOf(i)));
    }
    assertU(commit());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> parse(String json) throws Exception {
    return (Map<String, Object>) ObjectBuilder.fromJSON(json);
  }

  /** The (id, score) list of a response, in rank order. */
  @SuppressWarnings("unchecked")
  private static List<String> ranking(Map<String, Object> rsp) {
    Map<String, Object> response = (Map<String, Object>) rsp.get("response");
    List<Map<String, Object>> docs = (List<Map<String, Object>>) response.get("docs");
    List<String> out = new ArrayList<>();
    out.add("numFound=" + response.get("numFound"));
    for (Map<String, Object> d : docs) {
      out.add(d.get("id") + "@" + d.get("score"));
    }
    return out;
  }

  /**
   * A query where pruning would otherwise engage -- a boosted multi-clause disjunction with a small
   * rows -- run four ways. The result list and every score must be byte-identical to the
   * uninstrumented run.
   */
  @Test
  public void testResultsAndScoresAreUnchanged() throws Exception {
    ModifiableSolrParams base =
        params(
            "q", "{!bool cache=false should=$c1 should=$c2 should=$c3}",
            "c1", "{!tap tag=alpha v=$q1}",
            "q1", "content:alpha^5",
            "c2", "{!tap tag=beta v=$q2}",
            "q2", "content:beta^2",
            "c3", "{!tap tag=delta v=$q3}",
            "q3", "content:delta^10",
            "rows", "25",
            "fl", "id,score",
            "sort", "score desc, id asc");

    List<String> baseline = ranking(parse(JQ(req(base))));
    assertTrue("the baseline must actually return documents", baseline.size() > 1);

    String[][] variants = {
      {"clauseStats", "true", "clauseStats.exact", "true", "clauseStats.collect", "score"},
      {"clauseStats", "true", "clauseStats.exact", "false", "clauseStats.collect", "score"},
      {"clauseStats", "true", "clauseStats.exact", "true", "clauseStats.collect", "count"},
      {"clauseStats", "true", "clauseStats.exact", "false", "clauseStats.collect", "count"},
      {"clauseStats", "true", "clauseStats.sample", "0.1"},
    };

    for (String[] variant : variants) {
      ModifiableSolrParams p = new ModifiableSolrParams(base);
      for (int i = 0; i < variant.length; i += 2) {
        p.set(variant[i], variant[i + 1]);
      }
      assertEquals(
          "instrumentation changed the result list or scores: " + p,
          baseline,
          ranking(parse(JQ(req(p)))));
    }
  }

  /** The wrapper must not change scores even when the same query is expressed without it. */
  @Test
  public void testWrappedAndUnwrappedQueriesScoreIdentically() throws Exception {
    List<String> wrapped =
        ranking(
            parse(
                JQ(
                    req(
                        "q", "{!bool cache=false should=$c1 should=$c2}",
                        "c1", "{!tap tag=a v=$q1}",
                        "q1", "content:alpha^5",
                        "c2", "{!tap tag=b v=$q2}",
                        "q2", "content:delta^10",
                        "rows", "25",
                        "fl", "id,score",
                        "sort", "score desc, id asc",
                        "clauseStats", "true"))));

    List<String> plain =
        ranking(
            parse(
                JQ(
                    req(
                        "q", "{!bool cache=false should=$q1 should=$q2}",
                        "q1", "content:alpha^5",
                        "q2", "content:delta^10",
                        "rows", "25",
                        "fl", "id,score",
                        "sort", "score desc, id asc"))));

    assertEquals("the tap wrapper must be invisible to scoring", plain, wrapped);
  }

  // ------------------------------------------------------------------ loud failure under pruning

  /**
   * The belt-and-braces mechanism: {@code exact=true} under a pruning score mode throws rather than
   * quietly under-reporting.
   *
   * Delete the isExhaustive check in TapQuery.createWeight and this goes red.
   */
  @Test
  public void testExactUnderPruningScoreModeThrows() throws Exception {
    ModifiableSolrParams p = new ModifiableSolrParams();
    p.set(ClauseStatsConfig.ENABLE, "true");

    try (SolrQueryRequest req = req("q", "*:*")) {
      req.getContext().put(ClauseStats.KEY, new ClauseStats(ClauseStatsConfig.parse(p)));
      SolrRequestInfo.setRequestInfo(new SolrRequestInfo(req, new SolrQueryResponse()));
      try {
        IndexSearcher searcher = req.getSearcher();
        TapQuery q = new TapQuery(new TermQuery(new Term("content", "alpha")), "t", null);

        // TOP_SCORES is the pruning mode: block-max WAND may skip clauses entirely.
        assertFalse(ScoreMode.TOP_SCORES.isExhaustive());
        SolrException e =
            expectThrows(
                SolrException.class, () -> q.createWeight(searcher, ScoreMode.TOP_SCORES, 1f));
        assertEquals(SolrException.ErrorCode.SERVER_ERROR.code, e.code());
        assertTrue(e.getMessage(), e.getMessage().contains("clauseStats.exact=true"));

        // The same query under an exhaustive mode is fine.
        assertTrue(ScoreMode.COMPLETE.isExhaustive());
        assertTrue(q.createWeight(searcher, ScoreMode.COMPLETE, 1f) instanceof TapWeight);
      } finally {
        SolrRequestInfo.clearRequestInfo();
      }
    }
  }

  /** With exact=false a pruning mode is allowed through, and the pass-through is unwrapped. */
  @Test
  public void testInexactAllowsPruningScoreMode() throws Exception {
    ModifiableSolrParams p = new ModifiableSolrParams();
    p.set(ClauseStatsConfig.ENABLE, "true");
    p.set(ClauseStatsConfig.EXACT, "false");

    try (SolrQueryRequest req = req("q", "*:*")) {
      req.getContext().put(ClauseStats.KEY, new ClauseStats(ClauseStatsConfig.parse(p)));
      SolrRequestInfo.setRequestInfo(new SolrRequestInfo(req, new SolrQueryResponse()));
      try {
        TapQuery q = new TapQuery(new TermQuery(new Term("content", "alpha")), "t", null);
        Weight w = q.createWeight(req.getSearcher(), ScoreMode.TOP_SCORES, 1f);
        assertTrue("exact=false must instrument rather than throw", w instanceof TapWeight);
      } finally {
        SolrRequestInfo.clearRequestInfo();
      }
    }
  }

  // -------------------------------------------------------- identity pass-through by exclusion

  /**
   * A tag excluded by {@code clauseStats.tags} yields the inner {@link Weight} <em>itself</em>, not
   * a no-op wrapper -- the instance-level counterpart of
   * {@link TapQueryTest#testIdentityPassThroughWhenClauseStatsAbsent}.
   */
  @Test
  public void testExcludedTagReturnsInnerWeightByIdentity() throws Exception {
    ModifiableSolrParams p = new ModifiableSolrParams();
    p.set(ClauseStatsConfig.ENABLE, "true");
    p.set(ClauseStatsConfig.TAGS, "content.*");

    try (SolrQueryRequest req = req("q", "*:*")) {
      req.getContext().put(ClauseStats.KEY, new ClauseStats(ClauseStatsConfig.parse(p)));
      SolrRequestInfo.setRequestInfo(new SolrRequestInfo(req, new SolrQueryResponse()));
      try {
        IndexSearcher searcher = req.getSearcher();
        FixedWeightQuery inner = new FixedWeightQuery(new TermQuery(new Term("content", "alpha")));

        Weight excluded =
            new TapQuery(inner, "recency", null).createWeight(searcher, ScoreMode.COMPLETE, 1f);
        assertSame(
            "an excluded tag must return the inner Weight instance itself",
            inner.produced,
            excluded);

        // ...while a selected tag is instrumented.
        Weight selected =
            new TapQuery(new TermQuery(new Term("content", "alpha")), "content.phrase", null)
                .createWeight(searcher, ScoreMode.COMPLETE, 1f);
        assertTrue(selected instanceof TapWeight);
      } finally {
        SolrRequestInfo.clearRequestInfo();
      }
    }
  }

  // --------------------------------------------------------------- SolrRequestInfo visibility

  /**
   * Asserted rather than trusted: the thread running {@code IndexSearcher.createWeight} can see the
   * request, so {@code ClauseStats.current()} finds the accumulator.
   */
  @Test
  public void testRequestInfoIsVisibleFromCreateWeight() throws Exception {
    ModifiableSolrParams p = new ModifiableSolrParams();
    p.set(ClauseStatsConfig.ENABLE, "true");

    try (SolrQueryRequest req = req("q", "*:*")) {
      ClauseStats stats = new ClauseStats(ClauseStatsConfig.parse(p));
      req.getContext().put(ClauseStats.KEY, stats);
      SolrRequestInfo.setRequestInfo(new SolrRequestInfo(req, new SolrQueryResponse()));
      try {
        assertSame("ClauseStats.current() must find the request-scoped accumulator",
            stats, ClauseStats.current());

        // And createWeight resolves it, registering the tag. COMPLETE, not the TOP_SCORES that
        // IndexSearcher.search would pick -- under exact=true that is the loud failure covered by
        // testExactUnderPruningScoreModeThrows.
        IndexSearcher searcher = req.getSearcher();
        Query q = new TapQuery(new TermQuery(new Term("content", "alpha")), "probe", null);
        assertTrue(
            searcher.createWeight(searcher.rewrite(q), ScoreMode.COMPLETE, 1f) instanceof TapWeight);
        assertEquals(1, stats.registeredTagCount());
      } finally {
        SolrRequestInfo.clearRequestInfo();
      }
    }
  }

  /**
   * Without a request on the thread, resolution returns null and costs nothing.
   *
   * On a fresh thread, because the test harness owns the request info on the main one and clearing
   * it here would unbalance its book-keeping.
   */
  @Test
  public void testCurrentIsNullWithoutARequest() throws Exception {
    ClauseStats[] seen = new ClauseStats[1];
    boolean[] ran = {false};
    Thread t =
        new Thread(
            () -> {
              seen[0] = ClauseStats.current();
              ran[0] = true;
            });
    t.start();
    t.join();
    assertTrue(ran[0]);
    assertNull("a thread with no SolrRequestInfo must resolve to null", seen[0]);
  }

  /** A query whose createWeight hands out one fixed instance, so identity can be asserted. */
  private static final class FixedWeightQuery extends Query {
    private final Query delegate;
    Weight produced;

    FixedWeightQuery(Query delegate) {
      this.delegate = delegate;
    }

    @Override
    public Weight createWeight(IndexSearcher s, ScoreMode mode, float boost) throws java.io.IOException {
      if (produced == null) {
        produced = delegate.createWeight(s, mode, boost);
      }
      return produced;
    }

    @Override
    public void visit(org.apache.lucene.search.QueryVisitor v) {
      delegate.visit(v);
    }

    @Override
    public String toString(String f) {
      return "fixed(" + delegate.toString(f) + ")";
    }

    @Override
    public boolean equals(Object o) {
      return sameClassAs(o) && delegate.equals(((FixedWeightQuery) o).delegate);
    }

    @Override
    public int hashCode() {
      return classHash() * 31 + delegate.hashCode();
    }
  }
}
