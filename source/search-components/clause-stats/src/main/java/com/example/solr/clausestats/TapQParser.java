package com.example.solr.clausestats;

import java.util.Optional;
import org.apache.lucene.search.Query;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.SyntaxError;

final class TapQParser extends QParser {

  static final String TAG = "tag";
  static final String COLLECT = "collect";
  static final String DEF_TYPE = "defType";

  TapQParser(String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    super(qstr, localParams, params, req);
  }

  @Override
  public Query parse() throws SyntaxError {
    SolrParams local = localParams == null ? SolrParams.of() : localParams;
    String tag = TagSelector.validate(local.get(TAG));
    Optional<CollectMode> collect = CollectMode.parseOptional(local.get(COLLECT));
    Query inner = subQuery(qstr, local.get(DEF_TYPE, "lucene")).getQuery();
    return inner == null ? null : new TapQuery(inner, tag, collect);
  }
}
