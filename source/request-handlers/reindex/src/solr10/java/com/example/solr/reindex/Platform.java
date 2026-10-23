package com.example.solr.reindex;

import java.io.IOException;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.impl.HttpSolrClientBase;
import org.apache.solr.client.solrj.impl.HttpSolrClientBuilderBase;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
import org.apache.solr.common.util.NamedList;

final class Platform {

  private Platform() {}

  static HttpSolrClientBuilderBase<?, HttpJettySolrClient> httpClient() {
    return new HttpJettySolrClient.Builder();
  }

  static NamedList<Object> request(
      HttpSolrClientBase client, String baseUrl, SolrRequest<?> request, String core)
      throws SolrServerException, IOException {
    return client.requestWithBaseUrl(baseUrl, request, core);
  }
}
