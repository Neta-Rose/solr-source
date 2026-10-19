package com.example.solr.namedhighlighting;

import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.QParserPlugin;

/** Registers {@code {!named name=... defType=... v=...}}. */
public final class NamedQParserPlugin extends QParserPlugin {

  public static final String NAME = "named";

  @Override
  public QParser createParser(
      String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    return new NamedQParser(qstr, localParams, params, req);
  }
}
