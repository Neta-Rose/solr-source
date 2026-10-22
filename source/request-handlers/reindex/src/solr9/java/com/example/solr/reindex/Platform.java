package com.example.solr.reindex;

import org.apache.solr.client.solrj.impl.Http2SolrClient;
import org.apache.solr.client.solrj.impl.HttpSolrClientBuilderBase;

final class Platform {

  private Platform() {}

  static HttpSolrClientBuilderBase<?, Http2SolrClient> httpClient() {
    return new Http2SolrClient.Builder();
  }
}
