package com.example.solr.testing;

import java.io.IOException;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.common.params.SolrParams;

/** An {@link EmbeddedSolr} core started once per test class from a classpath config set. */
public final class EmbeddedSolrExtension extends SolrFixtureExtension {

  private final String configSet;
  private EmbeddedSolr solr;

  private EmbeddedSolrExtension(String configSet) {
    this.configSet = configSet;
  }

  public static EmbeddedSolrExtension withConfigSet(String classpathResource) {
    return new EmbeddedSolrExtension(classpathResource);
  }

  @Override
  void start() throws IOException {
    solr = EmbeddedSolr.start(ConfigSets.fromClasspath(configSet));
  }

  @Override
  void stop() throws IOException {
    solr.close();
  }

  public <T> T inRequest(SolrParams params, EmbeddedSolr.RequestBody<T> body) throws Exception {
    return solr.inRequest(params, body);
  }

  @Override
  public SolrClient client() {
    return solr.client();
  }

  @Override
  public String collection() {
    return solr.collection();
  }
}
