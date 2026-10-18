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

import org.apache.lucene.search.Query;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.QParserPlugin;
import org.apache.solr.search.SyntaxError;

/**
 * Registers the {@code tap} local-param parser: {@code {!tap tag=content.phrase v=$p1}}.
 *
 * Local params:
 *   tag       required; the attribution label, dots denoting hierarchy, [A-Za-z0-9_.-]{1,128}
 *   v         the inner query, standard local-param convention, may be a $ref
 *   defType   parser for the inner query, default "lucene"
 *   collect   per-clause override of clauseStats.collect
 */
public class TapQParserPlugin extends QParserPlugin {

  public static final String NAME = "tap";

  @Override
  public QParser createParser(
      String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    return new QParser(qstr, localParams, params, req) {
      @Override
      public Query parse() throws SyntaxError {
        // Validation happens even when clauseStats is off, so a typo in a tag fails the same way in
        // every environment rather than only where the feature is switched on.
        String tag = TagSelector.validate(localParams == null ? null : localParams.get("tag"));
        CollectMode override = CollectMode.parseOrNull(localParams.get("collect"));

        // qstr arrives already resolved from v= or the trailing text, including the v=$ref form the
        // production query generator emits.
        Query inner = subQuery(qstr, localParams.get("defType", "lucene")).getQuery();
        return inner == null ? null : new TapQuery(inner, tag, override);
      }
    };
  }
}
