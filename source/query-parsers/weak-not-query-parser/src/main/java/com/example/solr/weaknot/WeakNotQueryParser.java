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
import org.apache.lucene.queries.spans.SpanNotQuery;
import org.apache.lucene.queries.spans.SpanOrQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.schema.FieldType;
import org.apache.solr.search.QParser;
import org.apache.solr.search.QParserPlugin;
import org.apache.solr.search.QueryParsing;
import org.apache.solr.search.SyntaxError;

/**
 * Registers the {@code weakNot} local-param parser: a soft, per-occurrence NOT instead of the
 * document-level NOT a plain {@code MUST_NOT} gives you.
 *
 * <p>{@code content:iron AND NOT content:"iron man"} throws away every document that contains
 * "iron man" anywhere, even one like {@code "iron man is digging iron"} that also uses "iron" on
 * its own. weakNot keeps that document: it matches every occurrence of the include term/phrase
 * except the ones sitting inside an excluded phrase, so a document matches as long as at least one
 * "free" occurrence survives.
 *
 * <p>This is exactly what Lucene's span queries are for -- {@link SpanNotQuery} already does
 * "spans from A that don't overlap spans from B" -- so the plugin itself does no scoring or
 * matching work of its own; it only translates local params into a small tree of stock
 * {@code org.apache.lucene.queries.spans} classes. Per-word phrase and wildcard analysis is
 * factored into {@link SpanPhraseBuilder}, shared by the include side and every {@code not=}
 * exclusion.
 *
 * <h2>Local params</h2>
 *
 * <ul>
 *   <li>{@code f} -- the field to search. Falls back to the request's {@code df} default field.
 *   <li>{@code v} / trailing text -- the include term or phrase, e.g. {@code iron}.
 *   <li>{@code not} -- a soft-exclude phrase or term; repeatable for multiple exclusions (same
 *       convention as {@code must}/{@code should} on {@code {!bool}}).
 *   <li>{@code before}, {@code after} -- how many extra token positions immediately before/after
 *       an excluded span also count as "in its context" and get swallowed too (default {@code 0}:
 *       only the positions the excluded phrase itself covers are removed).
 *   <li>{@code slop} -- phrase slop applied when building each multi-word phrase (include and
 *       every {@code not=}), letting "iron man" also soft-match "iron * man".
 * </ul>
 *
 * <p>{@code before}/{@code after} are deliberately not passed straight through as {@code
 * SpanNotQuery}'s own {@code pre}/{@code post} constructor arguments: those are defined relative
 * to the *include* span (how far past its own start/end to look for an exclude span), which
 * inverts the direction most people expect from names like "pre"/"post" applied to the excluded
 * phrase -- {@code post} is what widens the window *before* the exclusion, not after it. {@code
 * before}/{@code after} are defined the way they read, relative to the excluded phrase, with the
 * swap to {@code pre}/{@code post} handled once here.
 *
 * <p>Both the include text and every {@code not=} phrase may use Lucene/Solr's {@code *} and
 * {@code ?} wildcards on a per-word basis, e.g. {@code not="iron m?n"} to also catch "iron m3n" /
 * "iron m4n" obfuscations of "iron man".
 *
 * <h2>Example</h2>
 *
 * <pre>{@code
 * q={!weakNot f=content not="iron man" not="iron shield" not="white iron"}iron
 * }</pre>
 *
 * Given "iron man is best", "i love to dig iron" and "iron man is digging iron", this matches the
 * second and third documents: the third still has a free "iron" outside the "iron man" span, the
 * first does not.
 */
public class WeakNotQueryParser extends QParserPlugin {

  public static final String NAME = "weakNot";

  @Override
  public QParser createParser(
      String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    return new QParser(qstr, localParams, params, req) {
      @Override
      public Query parse() throws SyntaxError {
        SolrParams lp = localParams == null ? SolrParams.of() : localParams;

        String field = lp.get(QueryParsing.F, params.get(CommonParams.DF));
        if (field == null) {
          throw new SyntaxError(
              "weakNot: no field given (use f=<field>, or set a default via df=<field>)");
        }

        // qstr arrives already resolved from v=/trailing text by QParser.getParser, same as every
        // other local-param parser (see e.g. {!prefix} or {!field}).
        String includeText = qstr;
        if (includeText == null || includeText.isBlank()) {
          throw new SyntaxError("weakNot: no query text supplied (use v=... or trailing text)");
        }

        int phraseSlop = lp.getInt("slop", 0);
        int before = lp.getInt("before", 0);
        int after = lp.getInt("after", 0);
        if (phraseSlop < 0 || before < 0 || after < 0) {
          throw new SyntaxError("weakNot: slop/before/after must be >= 0");
        }

        FieldType fieldType = req.getSchema().getFieldTypeNoEx(field);
        if (fieldType == null) {
          throw new SyntaxError("weakNot: unknown field '" + field + "'");
        }
        Analyzer analyzer = fieldType.getQueryAnalyzer();

        SpanQuery include;
        try {
          include = SpanPhraseBuilder.build(field, includeText, phraseSlop, fieldType, analyzer);
        } catch (IOException e) {
          throw new SyntaxError("weakNot: failed to analyze '" + includeText + "'", e);
        }
        if (include == null) {
          // Analysis removed every token (e.g. pure stopwords) -- nothing to search for.
          return new MatchNoDocsQuery(
              "weakNot: '" + includeText + "' analyzed to no terms in field " + field);
        }

        String[] notPhrases = lp.getParams("not");
        if (notPhrases == null || notPhrases.length == 0) {
          // No soft-exclusions requested: behaves like a plain span term/phrase query.
          return include;
        }

        List<SpanQuery> excludes = new ArrayList<>(notPhrases.length);
        for (String phrase : notPhrases) {
          if (phrase == null || phrase.isBlank()) {
            continue;
          }
          SpanQuery exclude;
          try {
            exclude = SpanPhraseBuilder.build(field, phrase, phraseSlop, fieldType, analyzer);
          } catch (IOException e) {
            throw new SyntaxError("weakNot: failed to analyze not=\"" + phrase + "\"", e);
          }
          if (exclude != null) {
            excludes.add(exclude);
          }
        }
        if (excludes.isEmpty()) {
          // Every not= phrase analyzed away to nothing -- there is nothing to exclude.
          return include;
        }
        SpanQuery exclude =
            excludes.size() == 1
                ? excludes.get(0)
                : new SpanOrQuery(excludes.toArray(new SpanQuery[0]));
        // See the class javadoc: SpanNotQuery's pre/post are before/after the *include* span, the
        // reverse of before/after relative to the excluded phrase, hence the swapped argument order.
        return new SpanNotQuery(include, exclude, after, before);
      }
    };
  }
}
