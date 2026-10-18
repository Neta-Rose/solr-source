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

import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.Weight;
import org.apache.lucene.store.Directory;
import org.apache.lucene.tests.index.RandomIndexWriter;
import org.apache.lucene.tests.util.LuceneTestCase;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/** {@link TapQuery}'s Query contract, and the zero-cost identity pass-through when disabled. */
public class TapQueryTest extends LuceneTestCase {

  private Directory dir;
  private IndexReader reader;
  private IndexSearcher searcher;

  @Override
  public void setUp() throws Exception {
    super.setUp();
    dir = newDirectory();
    RandomIndexWriter w = new RandomIndexWriter(random(), dir);
    for (int i = 0; i < 20; i++) {
      Document d = new Document();
      d.add(new Field("content", i % 2 == 0 ? "alpha beta" : "gamma", TextField.TYPE_NOT_STORED));
      w.addDocument(d);
    }
    reader = w.getReader();
    w.close();
    searcher = newSearcher(reader);
  }

  @Override
  public void tearDown() throws Exception {
    reader.close();
    dir.close();
    super.tearDown();
  }

  private static TapQuery tap(String tag, String term, CollectMode mode) {
    return new TapQuery(new TermQuery(new Term("content", term)), tag, mode);
  }

  // ------------------------------------------------------------------ equals / hashCode contract

  public void testEqualsAndHashCodeIncludeTagAndOverride() {
    TapQuery a = tap("x", "alpha", null);
    TapQuery same = tap("x", "alpha", null);
    assertEquals(a, same);
    assertEquals(a.hashCode(), same.hashCode());

    // Same inner query, different tag -> a different query, so caches keep them apart.
    assertNotEquals(a, tap("y", "alpha", null));
    // Same inner query and tag, different collect override.
    assertNotEquals(a, tap("x", "alpha", CollectMode.COUNT));
    assertNotEquals(tap("x", "alpha", CollectMode.COUNT), tap("x", "alpha", CollectMode.SCORE));
    // Different inner query.
    assertNotEquals(a, tap("x", "gamma", null));
  }

  public void testNotEqualToItsInnerQuery() {
    Query inner = new TermQuery(new Term("content", "alpha"));
    assertNotEquals(inner, new TapQuery(inner, "x", null));
    assertNotEquals(new TapQuery(inner, "x", null), inner);
  }

  // --------------------------------------------------------------------------------- rewrite

  public void testRewriteReturnsSelfWhenInnerIsStable() throws Exception {
    TapQuery q = tap("x", "alpha", null);
    assertSame("a stable inner query must not cause rewrapping", q, q.rewrite(searcher));
  }

  public void testRewritePreservesTagAndOverride() throws Exception {
    // A BooleanQuery with a single SHOULD rewrites to its inner clause, so the wrapper must rewrap.
    BooleanQuery inner =
        new BooleanQuery.Builder()
            .add(new TermQuery(new Term("content", "alpha")), BooleanClause.Occur.SHOULD)
            .build();
    TapQuery q = new TapQuery(inner, "mytag", CollectMode.COUNT);
    Query rewritten = q.rewrite(searcher);

    assertTrue("expected a TapQuery, got " + rewritten.getClass(), rewritten instanceof TapQuery);
    TapQuery t = (TapQuery) rewritten;
    assertEquals("mytag", t.getTag());
    assertNotSame(q, t);
    // Rewriting again is idempotent once the inner query is stable.
    assertSame(t, t.rewrite(searcher));
  }

  // ----------------------------------------------------------------------------------- visit

  /** The wrapper must be transparent to term extraction, highlighting and interval queries. */
  public void testVisitDelegatesWithoutIntroducingANode() {
    Query inner =
        new BooleanQuery.Builder()
            .add(new TermQuery(new Term("content", "alpha")), BooleanClause.Occur.SHOULD)
            .add(new TermQuery(new Term("content", "beta")), BooleanClause.Occur.SHOULD)
            .build();

    Set<Term> withoutWrapper = new HashSet<>();
    inner.visit(QueryVisitor.termCollector(withoutWrapper));

    Set<Term> withWrapper = new HashSet<>();
    new TapQuery(inner, "x", null).visit(QueryVisitor.termCollector(withWrapper));

    assertEquals("term extraction must be identical with and without the wrapper",
        withoutWrapper, withWrapper);
    assertFalse(withWrapper.isEmpty());
  }

  // --------------------------------------------------------------------------------- toString

  public void testToStringNamesTheTagAndInnerQuery() {
    String s = tap("content.phrase", "alpha", null).toString("content");
    assertTrue(s, s.startsWith("tap(content.phrase,"));
    assertTrue(s, s.contains("alpha"));
  }

  // ---------------------------------------------------------------- identity pass-through

  /**
   * With no clauseStats on the request, {@code createWeight} must return the <em>inner Weight
   * instance itself</em>.
   *
   * {@code assertSame}, not {@code assertEquals}. Returning an equal-but-wrapping no-op weight would
   * satisfy equality while still costing a virtual call per document of every query in the process,
   * which is exactly what must not happen when the feature is switched off.
   *
   * There is no SolrRequestInfo on this thread, so {@code ClauseStats.current()} returns null --
   * the same state as any ordinary query in a process where nobody asked for clause stats.
   */
  public void testIdentityPassThroughWhenClauseStatsAbsent() throws Exception {
    SentinelQuery inner = new SentinelQuery(new TermQuery(new Term("content", "alpha")));
    TapQuery q = new TapQuery(inner, "x", null);

    Weight tapped = q.createWeight(searcher, ScoreMode.COMPLETE, 1f);

    assertNotNull(inner.produced);
    assertSame(
        "with clauseStats absent, createWeight must return the inner Weight *instance*",
        inner.produced,
        tapped);
    assertFalse("must not be wrapped at all", tapped instanceof TapWeight);
  }

  /**
   * A query that hands out one fixed {@link Weight} instance, so identity can be asserted with
   * {@code assertSame} rather than merely comparing classes.
   */
  private static final class SentinelQuery extends Query {
    private final Query delegate;
    Weight produced;

    SentinelQuery(Query delegate) {
      this.delegate = delegate;
    }

    @Override
    public Weight createWeight(IndexSearcher s, ScoreMode mode, float boost) throws IOException {
      if (produced == null) {
        produced = delegate.createWeight(s, mode, boost);
      }
      return produced;
    }

    @Override
    public void visit(QueryVisitor v) {
      delegate.visit(v);
    }

    @Override
    public String toString(String f) {
      return "sentinel(" + delegate.toString(f) + ")";
    }

    @Override
    public boolean equals(Object o) {
      return sameClassAs(o) && delegate.equals(((SentinelQuery) o).delegate);
    }

    @Override
    public int hashCode() {
      return classHash() * 31 + delegate.hashCode();
    }
  }
}
