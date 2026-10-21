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
              CasWriter writer = new CasWriter(request.getCore(), Optional.empty(), List.of());
              long mark = writer.mark();
              return writer.upsertSince(
                  List.of(doc("cas-1", "copied"), doc("cas-2", "copied")),
                  mark,
                  id -> false,
                  CasWriterIT::unrecorded);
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
            request -> new CasWriter(request.getCore(), Optional.empty(), List.of()).mark());
    solr.index(List.of(doc("cas-3", "live")));

    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request ->
                new CasWriter(request.getCore(), Optional.empty(), List.of())
                    .upsertSince(
                        List.of(doc("cas-3", "copied")),
                        mark,
                        id -> false,
                        CasWriterIT::unrecorded));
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
            request -> new CasWriter(request.getCore(), Optional.empty(), List.of()).mark());
    solr.client().deleteById(solr.collection(), "cas-4");
    solr.client().commit(solr.collection());

    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request ->
                new CasWriter(request.getCore(), Optional.empty(), List.of())
                    .upsertSince(
                        List.of(doc("cas-4", "copied")),
                        mark,
                        id -> id.equals("cas-4"),
                        CasWriterIT::unrecorded));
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
              CasWriter writer = new CasWriter(request.getCore(), Optional.empty(), List.of());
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
          CasWriter writer = new CasWriter(request.getCore(), Optional.of("enrich"), List.of());
          return writer.upsertSince(
              List.of(doc("cas-7", "Enriched")),
              writer.mark(),
              id -> false,
              CasWriterIT::unrecorded);
        });
    solr.client().commit(solr.collection());

    SolrDocument stored = solr.client().getById(solr.collection(), "cas-7");
    assertThat(stored.getFieldValue("title_copy_s")).isEqualTo("Enriched");
  }

  @Test
  void neverResurrectsADocumentDeletedAfterTheMarkEvenOnceItsTombstoneIsGone() throws Exception {
    long mark =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> new CasWriter(request.getCore(), Optional.empty(), List.of()).mark());
    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request ->
                new CasWriter(request.getCore(), Optional.empty(), List.of())
                    .upsertSince(
                        List.of(doc("cas-8", "copied")),
                        mark,
                        id -> true,
                        CasWriterIT::unrecorded));
    solr.client().commit(solr.collection());

    assertThat(outcome).isEqualTo(new CasWriter.Outcome(0, 1));
    assertThat(exists("cas-8")).isFalse();
  }

  @Test
  void exactUpsertsOnlyReplaceTheSnapshotVersion() throws Exception {
    solr.index(List.of(doc("cas-9", "snap"), doc("cas-10", "snap")));
    CasWriter.Outcome outcome =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> {
              CasWriter writer = new CasWriter(request.getCore(), Optional.empty(), List.of());
              long version9 = writer.currentVersion("cas-9").orElseThrow();
              long version10 = writer.currentVersion("cas-10").orElseThrow();
              return writer.upsertExact(
                  List.of(
                      new StoredDocuments.Versioned(doc("cas-9", "reprocessed"), version9),
                      new StoredDocuments.Versioned(doc("cas-10", "stale"), version10 - 1)));
            });
    solr.client().commit(solr.collection());

    assertThat(outcome).isEqualTo(new CasWriter.Outcome(1, 1));
    assertThat(title("cas-9")).isEqualTo("reprocessed");
    assertThat(title("cas-10")).isEqualTo("snap");
  }

  @Test
  void dropsSkippedFieldsAndCopyFieldTargetsBeforeTheChainRuns() throws Exception {
    solr.inRequest(
        new ModifiableSolrParams(),
        request -> {
          CasWriter writer =
              new CasWriter(request.getCore(), Optional.empty(), List.of("category"));
          SolrInputDocument document = doc("cas-11", "fresh");
          document.addField("category", "dropped");
          document.addField("everything", "stale copy");
          return writer.upsertSince(
              List.of(document), writer.mark(), id -> false, CasWriterIT::unrecorded);
        });
    solr.client().commit(solr.collection());

    SolrDocument stored = solr.client().getById(solr.collection(), "cas-11");
    assertThat(stored.getFieldValue("category")).isNull();
    assertThat(
            solr.client()
                .query(solr.collection(), new ModifiableSolrParams().set("q", "everything:stale"))
                .getResults()
                .getNumFound())
        .isZero();
  }

  private static void unrecorded(String id, long version) {}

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
