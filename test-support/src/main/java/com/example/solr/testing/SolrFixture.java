package com.example.solr.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.NamedList;

/** A running Solr collection that integration tests index into and query. */
public interface SolrFixture {

  SolrClient client();

  String collection();

  default void index(Collection<SolrInputDocument> docs) {
    call(
        () -> {
          client().add(collection(), docs);
          return client().commit(collection());
        });
  }

  default NamedList<Object> query(SolrParams params) {
    return call(() -> client().query(collection(), params)).getResponse();
  }

  private static <T> T call(SolrCall<T> call) {
    try {
      return call.run();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (SolrServerException e) {
      throw new IllegalStateException(e);
    }
  }

  @FunctionalInterface
  interface SolrCall<T> {
    T run() throws IOException, SolrServerException;
  }
}
