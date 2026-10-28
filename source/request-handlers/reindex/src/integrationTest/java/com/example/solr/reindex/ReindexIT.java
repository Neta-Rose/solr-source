package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.common.SolrInputDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ReindexIT {

  private static final int DOCS = 2000;
  private static final long WITH_CHILDREN = DOCS + DOCS / 100;

  private static Cluster a;
  private static Cluster b;

  @BeforeAll
  static void start() throws Exception {
    a = Cluster.start(2);
    b = Cluster.start(2);
    a.create("src", 3, 1, 0);
    a.index("src", 0, DOCS);
  }

  @AfterAll
  static void stop() throws Exception {
    a.close();
    b.close();
  }

  @Test
  void reprocessCopiesEveryDocumentIntoAnotherLayout() throws Exception {
    b.create("copy", 2, 2, 0);

    Map<String, Object> status = b.run("copy", from("reprocess"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(b.documents("copy")).isEqualTo(a.documents("src"));
    b.assertReplicasConsistent("copy", WITH_CHILDREN);
  }

  @Test
  void reprocessRunsTheTargetChainAndAnalyzesOnceWithRebuiltReplicas() throws Exception {
    b.create("enriched", 2, 2, 0);

    Map<String, Object> status =
        b.run(
            "enriched",
            with(from("reprocess"), "update.chain", "enrich", "rebuildReplicas", "true"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(b.count("enriched", "title_copy_s:*")).isEqualTo(DOCS);
    assertThat(
            b
                .solr
                .getZkStateReader()
                .getClusterState()
                .getCollection("enriched")
                .getActiveSlices()
                .stream()
                .mapToInt(s -> s.getReplicas().size())
                .sum())
        .isEqualTo(4);
    b.assertReplicasConsistent("enriched", WITH_CHILDREN);
  }

  @Test
  void reprocessRefusesANonEmptyTarget() throws Exception {
    b.create("occupied", 1, 1, 0);
    b.index("occupied", 0, 1);

    Map<String, Object> status = b.run("occupied", from("reprocess"));

    assertThat(status.get("state")).isEqualTo("FAILED");
    assertThat((String) status.get("error")).contains("empty target");
  }

  @Test
  void reprocessRefusesFieldsItCannotReadBackUnlessAllowed() throws Exception {
    Path lossy = Files.createTempDirectory("lossy");
    try (var files = Files.list(Cluster.configSet())) {
      for (Path file : files.toList()) {
        Files.copy(file, lossy.resolve(file.getFileName()));
      }
    }
    Path schema = lossy.resolve("schema.xml");
    Files.writeString(
        schema,
        Files.readString(schema)
            .replace(
                "</schema>", "<field name=\"secret\" type=\"text\" stored=\"false\"/></schema>"));
    a.solr.uploadConfigSet(lossy, "lossy");
    CollectionAdminRequest.createCollection("lossysrc", "lossy", 1, 1)
        .process(a.solr.getSolrClient());
    a.solr.waitForActiveCollection("lossysrc", 1, 1);
    a.index("lossysrc", 0, 10);
    b.create("lossycopy", 1, 1, 0);

    Map<String, Object> refused = b.run("lossycopy", from("reprocess", "lossysrc"));
    Map<String, Object> allowed =
        b.run("lossycopy", with(from("reprocess", "lossysrc"), "allowLossy", "true"));

    assertThat((String) refused.get("error")).contains("secret");
    assertThat(allowed.get("state")).as("%s", allowed).isEqualTo("SUCCEEDED");
  }

  @Test
  void mirrorCopiesIndexFilesAndLeavesAWritableConsistentTarget() throws Exception {
    b.create("mirrored", 3, 1, 1);

    Map<String, Object> status = b.run("mirrored", from("mirror"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(status).doesNotContainKey("fallback");
    assertThat(b.documents("mirrored")).isEqualTo(a.documents("src"));
    b.index("mirrored", DOCS + 1, DOCS + 11);
    b.assertReplicasConsistent("mirrored", WITH_CHILDREN + 10);
  }

  @Test
  void mirrorKeepsOnlyTheScope() throws Exception {
    b.create("scoped", 3, 1, 0);

    Map<String, Object> status = b.run("scoped", with(from("mirror"), "fq", "num:[0 TO 499]"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(b.count("scoped", "*:*")).isEqualTo(500);
  }

  @Test
  void mirrorFallsBackToReprocessWhenTheLayoutsDiffer() throws Exception {
    b.create("resharded", 2, 1, 0);

    Map<String, Object> status = b.run("resharded", from("mirror"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(status).containsKey("fallback");
    assertThat(b.documents("resharded")).isEqualTo(a.documents("src"));
  }

  @Test
  void repairRewritesOnlyMissingAndOlderDocumentsInsideTheWindow() throws Exception {
    b.create("broken", 2, 1, 0);
    assertThat(b.run("broken", from("reprocess")).get("state")).isEqualTo("SUCCEEDED");
    b.solr.getSolrClient().deleteById("broken", ids(0, 50));
    b.index("broken", IntStream.range(50, 100).mapToObj(n -> changed(n, 5L, "stale")).toList());
    b.index("broken", IntStream.range(100, 150).mapToObj(n -> changed(n, 99L, "newer")).toList());
    b.index("broken", IntStream.range(150, 200).mapToObj(ReindexIT::retagged).toList());
    b.solr.getSolrClient().deleteById("broken", ids(1501, 1511));
    b.solr.getSolrClient().commit("broken");
    String[] repair =
        with(
            from("repair"),
            "fq",
            "num:[0 TO 999]",
            "compare.newer",
            "field(seq_l)",
            "compare.ignore",
            "tags");

    Map<String, Object> dry = b.run("broken", with(repair, "dryRun", "true"));
    long staleAfterDryRun = b.count("broken", "title:stale");
    Map<String, Object> repaired = b.run("broken", repair);

    assertThat(staleAfterDryRun).isEqualTo(50);
    assertThat(result(repaired))
        .containsEntry("missing", 50L)
        .containsEntry("differing", 50L)
        .containsEntry("targetNewer", 50L)
        .containsEntry("identical", 850L);
    assertThat(result(dry)).containsEntry("missing", 50L).doesNotContainKey("written");
    assertThat(b.count("broken", "title:stale")).isZero();
    assertThat(b.count("broken", "title:newer")).isEqualTo(50);
    assertThat(b.count("broken", "*:*")).isEqualTo(WITH_CHILDREN - 10);
  }

  @Test
  void anAbortedJobResumesFromItsCursors() throws Exception {
    b.create("resumed", 2, 1, 0);

    b.reindex(
        "resumed", with(from("reprocess"), "command", "start", "batchSize", "2", "writers", "1"));
    b.reindex("resumed", "command", "abort");
    Map<String, Object> aborted = b.await("resumed");
    Map<String, Object> resumed = b.run("resumed", "resume", "true");

    assertThat(aborted.get("state")).isEqualTo("ABORTED");
    assertThat(resumed.get("state")).as("%s", resumed).isEqualTo("SUCCEEDED");
    assertThat(b.documents("resumed")).isEqualTo(a.documents("src"));
  }

  private static String[] from(String mode) {
    return from(mode, "src");
  }

  private static String[] from(String mode, String collection) {
    return new String[] {
      "mode", mode, "source.zkHost", a.zkHost(), "source.collection", collection
    };
  }

  private static String[] with(String[] base, String... more) {
    String[] all = Arrays.copyOf(base, base.length + more.length);
    System.arraycopy(more, 0, all, base.length, more.length);
    return all;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> result(Map<String, Object> status) {
    return (Map<String, Object>) status.get("result");
  }

  private static List<String> ids(int from, int to) {
    return IntStream.range(from, to)
        .mapToObj(n -> (String) Cluster.doc(n).getFieldValue("id"))
        .toList();
  }

  private static SolrInputDocument changed(int n, long seq, String title) {
    SolrInputDocument doc = Cluster.doc(n);
    doc.setField("seq_l", seq);
    doc.setField("title", title);
    return doc;
  }

  private static SolrInputDocument retagged(int n) {
    SolrInputDocument doc = Cluster.doc(n);
    doc.setField("tags", List.of("retagged"));
    return doc;
  }
}
