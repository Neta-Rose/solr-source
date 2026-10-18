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
package com.example.solr.weaknot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.Reader;
import java.util.function.Consumer;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.queries.spans.SpanMultiTermQueryWrapper;
import org.apache.lucene.queries.spans.SpanNearQuery;
import org.apache.lucene.queries.spans.SpanOrQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import org.apache.lucene.queries.spans.SpanTermQuery;
import org.apache.lucene.search.WildcardQuery;
import org.apache.lucene.tests.analysis.CannedTokenStream;
import org.apache.lucene.tests.analysis.Token;
import org.junit.Test;

/**
 * Unit tests for {@link SpanPhraseBuilder} in isolation from Solr, using plain Lucene analyzers
 * (a real {@link StandardAnalyzer} for ordinary text, and {@link CannedTokenStream} to pin down
 * exactly how synonym positions and position-increment gaps are translated into spans).
 */
public class SpanPhraseBuilderTest {

  private static final String FIELD = "content";

  @Test
  public void testSingleWordBuildsSpanTermQuery() throws IOException {
    SpanQuery span = SpanPhraseBuilder.build(FIELD, "iron", 0, null, new StandardAnalyzer());
    assertTrue(span instanceof SpanTermQuery);
    assertEquals("iron", ((SpanTermQuery) span).getTerm().text());
  }

  @Test
  public void testTwoWordPhraseBuildsOrderedSpanNear() throws IOException {
    SpanQuery span = SpanPhraseBuilder.build(FIELD, "iron man", 2, null, new StandardAnalyzer());
    assertTrue(span instanceof SpanNearQuery);
    SpanNearQuery near = (SpanNearQuery) span;
    assertTrue("phrase words must stay in order", near.isInOrder());
    assertEquals(2, near.getSlop());
    assertEquals(2, near.getClauses().length);
    assertEquals("iron", ((SpanTermQuery) near.getClauses()[0]).getTerm().text());
    assertEquals("man", ((SpanTermQuery) near.getClauses()[1]).getTerm().text());
  }

  @Test
  public void testWildcardWordNormalizesAndWrapsInSpanMultiTermQuery() throws IOException {
    // fieldType=null: falls back to Analyzer#normalize, still applying the analyzer's lowercasing
    // (StandardAnalyzer's LowerCaseFilter is a MultiTermAwareComponent), exactly the case
    // exercised when a field type isn't a Solr TextField.
    SpanQuery span = SpanPhraseBuilder.build(FIELD, "M?N", 0, null, new StandardAnalyzer());
    assertTrue(span instanceof SpanMultiTermQueryWrapper);
    WildcardQuery wildcard = (WildcardQuery) ((SpanMultiTermQueryWrapper<?>) span).getWrappedQuery();
    assertEquals("m?n", wildcard.getTerm().text());
  }

  @Test
  public void testMixedLiteralAndWildcardWordsInOnePhrase() throws IOException {
    SpanQuery span = SpanPhraseBuilder.build(FIELD, "iron m?n", 0, null, new StandardAnalyzer());
    assertTrue(span instanceof SpanNearQuery);
    SpanQuery[] clauses = ((SpanNearQuery) span).getClauses();
    assertEquals(2, clauses.length);
    assertTrue(clauses[0] instanceof SpanTermQuery);
    assertTrue(clauses[1] instanceof SpanMultiTermQueryWrapper);
  }

  @Test
  public void testBlankTextBuildsNothing() throws IOException {
    assertNull(SpanPhraseBuilder.build(FIELD, "   ", 0, null, new StandardAnalyzer()));
  }

  /** Two tokens sharing a position (a synonym expansion) collapse into a SpanOrQuery. */
  @Test
  public void testSynonymPositionCollapsesToSpanOr() throws IOException {
    Token iron = new Token("iron", 0, 4);
    iron.setPositionIncrement(1);
    Token ferrous = new Token("ferrous", 0, 4);
    ferrous.setPositionIncrement(0); // same position as "iron"

    SpanQuery span = SpanPhraseBuilder.build(FIELD, "iron", 0, null, canned(iron, ferrous));
    assertTrue(span instanceof SpanOrQuery);
    SpanQuery[] clauses = ((SpanOrQuery) span).getClauses();
    assertEquals(2, clauses.length);
    assertEquals("iron", ((SpanTermQuery) clauses[0]).getTerm().text());
    assertEquals("ferrous", ((SpanTermQuery) clauses[1]).getTerm().text());
  }

  /** A word whose analysis leaves a position gap threads that gap through SpanNearQuery#addGap. */
  @Test
  public void testPositionGapBecomesSpanNearGapClause() throws IOException {
    Token first = new Token("iron", 0, 4);
    first.setPositionIncrement(1);
    Token second = new Token("clad", 5, 9);
    second.setPositionIncrement(3); // two positions were skipped

    SpanQuery span = SpanPhraseBuilder.build(FIELD, "ironclad", 0, null, canned(first, second));
    assertTrue(span instanceof SpanNearQuery);
    SpanNearQuery near = (SpanNearQuery) span;
    // clauses: [iron, <gap>, clad] -- the gap is itself a clause. SpanNearQuery's gap-clause type
    // is package-private, so it's identified by runtime class name rather than an instanceof.
    assertEquals(3, near.getClauses().length);
    assertEquals("SpanGapQuery", near.getClauses()[1].getClass().getSimpleName());
  }

  private static Analyzer canned(Token... tokens) {
    return new Analyzer() {
      @Override
      protected TokenStreamComponents createComponents(String fieldName) {
        Consumer<Reader> noopSource = reader -> {};
        TokenStream sink = new CannedTokenStream(tokens);
        return new TokenStreamComponents(noopSource, sink);
      }
    };
  }
}
