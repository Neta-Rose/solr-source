package com.example.solr.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.core.CoreContainer;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrQueryRequestBase;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;

/** A single in-process Solr core in a temporary home, built from a config set directory. */
public final class EmbeddedSolr implements SolrFixture, AutoCloseable {

  private static final String COLLECTION = "collection1";

  private final Path home;
  private final EmbeddedSolrServer server;

  private EmbeddedSolr(Path home, EmbeddedSolrServer server) {
    this.home = home;
    this.server = server;
  }

  public static EmbeddedSolr start(Path configSet) throws IOException {
    Path home = Directories.createTemp("solr-home");
    Path core = home.resolve(COLLECTION);
    Directories.copy(configSet, core.resolve("conf"));
    Files.writeString(home.resolve("solr.xml"), "<solr/>");
    Files.writeString(core.resolve("core.properties"), "name=" + COLLECTION);
    return new EmbeddedSolr(
        home, new EmbeddedSolrServer(CoreContainer.createAndLoad(home), COLLECTION));
  }

  /** Runs {@code body} on this thread inside a live request, as a search component would. */
  public <T> T inRequest(SolrParams params, RequestBody<T> body) throws Exception {
    try (SolrCore core = server.getCoreContainer().getCore(COLLECTION);
        SolrQueryRequest request = new SolrQueryRequestBase(core, params) {}) {
      SolrRequestInfo.setRequestInfo(new SolrRequestInfo(request, new SolrQueryResponse()));
      try {
        return body.apply(request);
      } finally {
        SolrRequestInfo.clearRequestInfo();
      }
    }
  }

  @Override
  public SolrClient client() {
    return server;
  }

  @Override
  public String collection() {
    return COLLECTION;
  }

  @Override
  public void close() throws IOException {
    try {
      server.close();
    } finally {
      Directories.delete(home);
    }
  }

  @FunctionalInterface
  public interface RequestBody<T> {
    T apply(SolrQueryRequest request) throws Exception;
  }
}
