package com.example.solr.reindex;

import org.apache.solr.common.params.SolrParams;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrQueryRequestBase;

final class CoreRequest extends SolrQueryRequestBase {

  CoreRequest(SolrCore core, SolrParams params) {
    super(core, params);
  }
}
