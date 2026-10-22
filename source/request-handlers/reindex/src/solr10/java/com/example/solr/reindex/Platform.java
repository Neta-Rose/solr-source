package com.example.solr.reindex;

import org.apache.solr.client.solrj.impl.HttpSolrClientBuilderBase;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;

final class Platform {

  private Platform() {}

  static HttpSolrClientBuilderBase<?, HttpJettySolrClient> httpClient() {
    return new HttpJettySolrClient.Builder();
  }
}
