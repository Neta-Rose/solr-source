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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.queries.spans.SpanMultiTermQueryWrapper;
import org.apache.lucene.queries.spans.SpanNearQuery;
import org.apache.lucene.queries.spans.SpanOrQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import org.apache.lucene.queries.spans.SpanTermQuery;
import org.apache.lucene.search.WildcardQuery;
import org.apache.lucene.util.BytesRef;
import org.apache.solr.schema.FieldType;
import org.apache.solr.schema.TextField;

/**
 * Turns a whitespace-separated word or phrase -- {@code iron}, {@code iron man}, {@code iron m?n}
 * -- into the {@link SpanQuery} that matches it. Both the include side and every {@code not=}
 * exclusion of {@link WeakNotQueryParser} go through this one path, so "what counts as a match for
 * this text" is defined exactly once.
 *
 * <p>Lucene stopped shipping a text-to-SpanQuery helper on {@code QueryBuilder} (which historically
 * only builds Boolean/Phrase queries), so this class is the minimal amount of code needed to get
 * the same result for spans: walk the field's real analyzer token-by-token and translate positions
 * directly into span classes, the same shape {@code PhraseQuery}/{@code MultiPhraseQuery} already
 * use internally.
 *
 * <p>Each whitespace-delimited word is handled one of two ways:
 *
 * <ul>
 *   <li><b>Literal</b> -- run through the field's query analyzer like an ordinary phrase clause.
 *       Multiple tokens at the same position (synonyms) collapse into a {@link SpanOrQuery};
 *       multiple positions within one word (e.g. a compound-splitting filter) chain into a
 *       {@link SpanNearQuery}, preserving any position-increment gap via {@link
 *       SpanNearQuery.Builder#addGap(int)}.
 *   <li><b>Wildcard</b> -- a word containing Lucene's {@code *}/{@code ?} metacharacters bypasses
 *       tokenization entirely (a tokenizer would just as likely shred a bare {@code ?} as treat it
 *       as a wildcard) and is normalized the same way Solr's own query parsers build {@link
 *       WildcardQuery} terms, via the field's multiterm analyzer where the field type defines one.
 * </ul>
 *
 * The resulting per-word spans are chained in order with a {@link SpanNearQuery}, giving the same
 * slop tolerance an ordinary Solr phrase query would.
 */
final class SpanPhraseBuilder {

  private SpanPhraseBuilder() {}

  /**
   * @param fieldType the field's type, consulted only for {@link TextField}'s multiterm analyzer
   *     when {@code text} contains a wildcard word; may be {@code null} if that refinement isn't
   *     available, in which case wildcard words fall back to {@code queryAnalyzer.normalize}.
   * @return the built span query, or {@code null} if {@code text} analyzed to no terms at all
   *     (e.g. it was made entirely of stopwords).
   */
  static SpanQuery build(
      String field, String text, int slop, FieldType fieldType, Analyzer queryAnalyzer)
      throws IOException {
    List<SpanQuery> words = new ArrayList<>();
    for (String word : text.trim().split("\\s+")) {
      if (word.isEmpty()) {
        continue;
      }
      SpanQuery wordSpan =
          isWildcard(word)
              ? wildcardSpan(field, word, fieldType, queryAnalyzer)
              : analyzedSpan(field, word, queryAnalyzer);
      if (wordSpan != null) {
        words.add(wordSpan);
      }
    }
    if (words.isEmpty()) {
      return null;
    }
    if (words.size() == 1) {
      return words.get(0);
    }
    SpanNearQuery.Builder near = new SpanNearQuery.Builder(field, true).setSlop(slop);
    words.forEach(near::addClause);
    return near.build();
  }

  private static boolean isWildcard(String word) {
    return word.indexOf(WildcardQuery.WILDCARD_STRING) >= 0
        || word.indexOf(WildcardQuery.WILDCARD_CHAR) >= 0;
  }

  private static SpanQuery wildcardSpan(
      String field, String word, FieldType fieldType, Analyzer queryAnalyzer) {
    // Same normalization Solr's own parsers use for WildcardQuery: TextField exposes a dedicated
    // multiterm analyzer (schema <analyzer type="multiterm">, falling back to the query analyzer's
    // filters marked multi-term-aware) so wildcard terms case-fold etc. consistently with ordinary
    // queries on the field.
    BytesRef normalized =
        fieldType instanceof TextField textField
            ? TextField.analyzeMultiTerm(field, word, textField.getMultiTermAnalyzer())
            : queryAnalyzer.normalize(field, word);
    WildcardQuery wildcard = new WildcardQuery(new Term(field, normalized));
    return new SpanMultiTermQueryWrapper<>(wildcard);
  }

  private static SpanQuery analyzedSpan(String field, String word, Analyzer analyzer)
      throws IOException {
    List<SpanQuery> positions = new ArrayList<>();
    List<Integer> gapBeforePosition = new ArrayList<>(); // gapBeforePosition[i] precedes positions[i+1]
    List<SpanQuery> currentGroup = null;

    try (TokenStream ts = analyzer.tokenStream(field, word)) {
      CharTermAttribute termAtt = ts.addAttribute(CharTermAttribute.class);
      PositionIncrementAttribute posIncAtt = ts.addAttribute(PositionIncrementAttribute.class);
      ts.reset();
      while (ts.incrementToken()) {
        int posInc = posIncAtt.getPositionIncrement();
        if (currentGroup == null) {
          currentGroup = new ArrayList<>();
        } else if (posInc > 0) {
          positions.add(collapse(currentGroup));
          gapBeforePosition.add(posInc - 1);
          currentGroup = new ArrayList<>();
        }
        currentGroup.add(new SpanTermQuery(new Term(field, termAtt.toString())));
      }
      ts.end();
    }
    if (currentGroup != null && !currentGroup.isEmpty()) {
      positions.add(collapse(currentGroup));
    }

    if (positions.isEmpty()) {
      return null; // e.g. word was a single stopword
    }
    if (positions.size() == 1) {
      return positions.get(0);
    }

    SpanNearQuery.Builder near = new SpanNearQuery.Builder(field, true).setSlop(0);
    near.addClause(positions.get(0));
    for (int i = 1; i < positions.size(); i++) {
      int gap = gapBeforePosition.get(i - 1);
      if (gap > 0) {
        near.addGap(gap);
      }
      near.addClause(positions.get(i));
    }
    return near.build();
  }

  /** One position's worth of tokens: a bare term, or an OR of synonyms sharing that position. */
  private static SpanQuery collapse(List<SpanQuery> group) {
    return group.size() == 1 ? group.get(0) : new SpanOrQuery(group.toArray(new SpanQuery[0]));
  }
}
