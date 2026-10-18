package com.example.solr.clausestats;

import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.QParserPlugin;

/** Registers {@code {!tap tag=... collect=... defType=... v=...}}. */
public final class TapQParserPlugin extends QParserPlugin {

  public static final String NAME = "tap";

  @Override
  public QParser createParser(
      String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    return new TapQParser(qstr, localParams, params, req);
  }
}
