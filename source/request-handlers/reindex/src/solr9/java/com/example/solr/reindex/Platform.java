package com.example.solr.reindex;

import java.io.IOException;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.impl.Http2SolrClient;
import org.apache.solr.client.solrj.impl.HttpSolrClientBase;
import org.apache.solr.client.solrj.impl.HttpSolrClientBuilderBase;
import org.apache.solr.common.util.NamedList;

final class Platform {

  private Platform() {}

  static HttpSolrClientBuilderBase<?, Http2SolrClient> httpClient() {
    return new Http2SolrClient.Builder();
  }

  @SuppressWarnings("deprecation")
  static NamedList<Object> request(
      HttpSolrClientBase client, String baseUrl, SolrRequest<?> request, String core)
      throws SolrServerException, IOException {
    request.setBasePath(baseUrl);
    return client.request(request, core);
  }
}
