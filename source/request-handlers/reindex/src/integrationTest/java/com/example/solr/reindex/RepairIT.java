package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class RepairIT {

  private static final String SOURCE = "good";
  private static final int DOCS = 1000;

  private static Cluster a;
  private static Cluster b;

  @BeforeAll
  static void start() throws Exception {
    a = Cluster.start(2);
    b = Cluster.start(2);
    a.create(SOURCE, 2, 1);
    a.index(SOURCE, IntStream.range(0, DOCS).mapToObj(n -> versioned(n, 10)).toList());
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      a.stop();
    } finally {
      b.stop();
    }
  }

  @AfterEach
  void leavesNothingBehind() throws Exception {
    a.assertNoLeftovers();
    b.assertNoLeftovers();
  }

  @Test
  void rewritesOnlyMissingAndOlderDocumentsInsideTheWindow() throws Exception {
    String target = "broken";
    b.create(target, 2, 2);
    b.index(
        target,
        Stream.of(
                range(200, 400).map(n -> retitled(versioned(n, 5), "stale")),
                range(400, 600).map(n -> retitled(versioned(n, 20), "target newer")),
                range(600, 800).map(n -> retagged(versioned(n, 10))),
                range(800, 900).map(n -> versioned(n, 10)),
                range(900, DOCS).map(n -> retitled(versioned(n, 5), "outside window")),
                IntStream.range(0, 15).mapToObj(Corpus::orphan))
            .flatMap(s -> s)
            .toList());
    String[] repair = {
      "mode", "repair",
      "source.zkHost", a.zkHost(),
      "source.collection", SOURCE,
      "fq", "num:[0 TO 899]",
      "compare.newer", "field(seq_l)",
      "compare.ignore", "tags"
    };

    Map<String, Object> dryRun = b.run(target, concat(repair, "dryRun", "true"));
    assertThat(dryRun.get("state")).as("%s", dryRun).isEqualTo("SUCCEEDED");
    assertThat(b.count(target, "title:stale")).isEqualTo(200);

    Map<String, Object> status = b.run(target, repair);

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    for (Map<String, Object> result : List.of(dryRun, status)) {
      assertThat(Cluster.result(result, "absent")).isEqualTo(200);
      assertThat(Cluster.result(result, "differing")).isEqualTo(200);
      assertThat(Cluster.result(result, "targetNewer")).isEqualTo(200);
      assertThat(Cluster.result(result, "identical")).isEqualTo(300);
    }
    Map<String, SolrDocument> repaired = b.documents(target, "-category:orphan");
    Map<String, SolrDocument> original = a.documents(SOURCE, "*:*");
    range(0, 400).forEach(n -> assertTitle(repaired, original, n, null));
    range(400, 600).forEach(n -> assertTitle(repaired, original, n, "target newer"));
    range(600, 900).forEach(n -> assertTitle(repaired, original, n, null));
    range(900, DOCS).forEach(n -> assertTitle(repaired, original, n, "outside window"));
    assertThat(b.count(target, "category:orphan")).isEqualTo(15);
    b.assertReplicasHold(target, DOCS + 15);
  }

  private static void assertTitle(
      Map<String, SolrDocument> repaired, Map<String, SolrDocument> original, int n, String title) {
    String id = Corpus.id(n);
    assertThat(repaired.get(id).getFieldValue("title"))
        .as("title of %s", id)
        .isEqualTo(title == null ? original.get(id).getFieldValue("title") : title);
  }

  private static SolrInputDocument versioned(int n, long seq) {
    SolrInputDocument doc = Corpus.document(n);
    doc.setField("seq_l", seq);
    return doc;
  }

  private static SolrInputDocument retitled(SolrInputDocument doc, String title) {
    doc.setField("title", title);
    return doc;
  }

  private static SolrInputDocument retagged(SolrInputDocument doc) {
    doc.setField("tags", "only-on-target");
    return doc;
  }

  private static Stream<Integer> range(int from, int to) {
    return IntStream.range(from, to).boxed();
  }

  private static String[] concat(String[] pairs, String... more) {
    return Stream.concat(Stream.of(pairs), Stream.of(more)).toArray(String[]::new);
  }
}
