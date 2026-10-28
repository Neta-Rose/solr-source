package com.example.solr.reindex.cluster;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.impl.CloudHttp2SolrClient;
import org.apache.solr.client.solrj.impl.CloudSolrClient;
import org.apache.solr.client.solrj.impl.HttpSolrClientBase;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
import org.apache.solr.common.util.NamedList;

/** The Solr 10 side of the few SolrJ calls whose signatures differ between Solr 9 and 10. */
final class Platform {

  private Platform() {}

  static CloudHttp2SolrClient cloudClient(
      List<String> zkHosts, Optional<String> chroot, Optional<Clusters.Credentials> credentials) {
    HttpJettySolrClient.Builder http =
        new HttpJettySolrClient.Builder()
            .withConnectionTimeout(15, TimeUnit.SECONDS)
            .withIdleTimeout(10, TimeUnit.MINUTES);
    credentials.ifPresent(c -> http.withBasicAuthCredentials(c.user(), c.password()));
    return new CloudSolrClient.Builder(zkHosts, chroot).withHttpClientBuilder(http).build();
  }

  static NamedList<Object> request(
      HttpSolrClientBase client, String baseUrl, SolrRequest<?> request, String core)
      throws SolrServerException, IOException {
    return client.requestWithBaseUrl(baseUrl, request, core);
  }
}
