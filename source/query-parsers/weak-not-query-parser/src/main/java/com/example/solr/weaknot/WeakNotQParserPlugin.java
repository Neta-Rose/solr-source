package com.example.solr.weaknot;

import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.QParserPlugin;

/** Registers {@code {!weakNot}}: a per-occurrence NOT built from Lucene span queries. */
public final class WeakNotQParserPlugin extends QParserPlugin {

  public static final String NAME = "weakNot";

  @Override
  public QParser createParser(
      String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    return new WeakNotQParser(qstr, localParams, params, req);
  }
}
