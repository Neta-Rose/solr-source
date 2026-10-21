package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolrExtension;
import java.util.List;
import java.util.Optional;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class CasWriterIT {

  @RegisterExtension
  static final EmbeddedSolrExtension solr = EmbeddedSolrExtension.withConfigSet("reindex/conf");

  @Test
  void writesNewDocumentsAndOverwritesOnesUntouchedSinceTheMark() throws Exception {
    solr.index(List.of(doc("cas-1", "old")));
    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> {
              CasWriter writer = new CasWriter(request.getCore(), Optional.empty());
              long mark = writer.mark();
              return writer.upsert(List.of(doc("cas-1", "copied"), doc("cas-2", "copied")), mark);
            });
    solr.client().commit(solr.collection());

    assertThat(outcome).isEqualTo(new CasWriter.Outcome(2, 0));
    assertThat(title("cas-1")).isEqualTo("copied");
    assertThat(title("cas-2")).isEqualTo("copied");
  }

  @Test
  void neverOverwritesADocumentChangedAfterTheMark() throws Exception {
    solr.index(List.of(doc("cas-3", "before")));
    long mark =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> new CasWriter(request.getCore(), Optional.empty()).mark());
    solr.index(List.of(doc("cas-3", "live")));

    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request ->
                new CasWriter(request.getCore(), Optional.empty())
                    .upsert(List.of(doc("cas-3", "copied")), mark));
    solr.client().commit(solr.collection());

    assertThat(outcome).isEqualTo(new CasWriter.Outcome(0, 1));
    assertThat(title("cas-3")).isEqualTo("live");
  }

  @Test
  void neverResurrectsADocumentDeletedAfterTheMark() throws Exception {
    solr.index(List.of(doc("cas-4", "before")));
    long mark =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> new CasWriter(request.getCore(), Optional.empty()).mark());
    solr.client().deleteById(solr.collection(), "cas-4");
    solr.client().commit(solr.collection());

    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request ->
                new CasWriter(request.getCore(), Optional.empty())
                    .upsert(List.of(doc("cas-4", "copied")), mark));
    solr.client().commit(solr.collection());

    assertThat(outcome).isEqualTo(new CasWriter.Outcome(0, 1));
    assertThat(exists("cas-4")).isFalse();
  }

  @Test
  void deletesOnlyTheExpectedVersion() throws Exception {
    solr.index(List.of(doc("cas-5", "a"), doc("cas-6", "b")));
    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> {
              CasWriter writer = new CasWriter(request.getCore(), Optional.empty());
              long current5 = writer.currentVersion("cas-5").orElseThrow();
              long current6 = writer.currentVersion("cas-6").orElseThrow();
              return writer.delete(
                  List.of(new IdVersion("cas-5", current5), new IdVersion("cas-6", current6 - 1)),
                  version -> true);
            });
    solr.client().commit(solr.collection());

    assertThat(outcome).isEqualTo(new CasWriter.Outcome(1, 1));
    assertThat(exists("cas-5")).isFalse();
    assertThat(exists("cas-6")).isTrue();
  }

  @Test
  void runsTheRequestedUpdateChain() throws Exception {
    solr.inRequest(
        new ModifiableSolrParams(),
        request -> {
          CasWriter writer = new CasWriter(request.getCore(), Optional.of("enrich"));
          return writer.upsert(List.of(doc("cas-7", "Enriched")), writer.mark());
        });
    solr.client().commit(solr.collection());

    SolrDocument stored = solr.client().getById(solr.collection(), "cas-7");
    assertThat(stored.getFieldValue("title_copy_s")).isEqualTo("Enriched");
  }

  private static boolean exists(String id) throws Exception {
    return solr.client().getById(solr.collection(), id) != null;
  }

  private static String title(String id) throws Exception {
    return (String) solr.client().getById(solr.collection(), id).getFieldValue("title");
  }

  private static SolrInputDocument doc(String id, String title) {
    SolrInputDocument doc = new SolrInputDocument();
    doc.addField("id", id);
    doc.addField("title", title);
    return doc;
  }
}
