package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ReprocessIT {

  private static final int SOURCE_DOCS = 3000;
  private static final String SOURCE = "src";

  private static Cluster a;
  private static Cluster b;

  @BeforeAll
  static void start() throws Exception {
    a = Cluster.start(3);
    b = Cluster.start(3);
    a.create(SOURCE, 3, 2);
    a.index(SOURCE, Corpus.documents(0, SOURCE_DOCS));
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      a.stop();
    } finally {
      b.stop();
    }
  }

  @Test
  void repairsATargetWithADifferentShardLayoutThroughItsOwnChain() throws Exception {
    String target = "repair";
    b.create(target, 2, 2);
    b.index(target, concat(staleCopies(0, 2000), orphans(30)));

    Map<String, Object> status = b.run(target, remote("update.chain", "enrich"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(Cluster.result(status, "missing")).isZero();
    assertThat(Cluster.result(status, "extra")).isZero();
    assertThat(b.count(target, "*:*")).isEqualTo(SOURCE_DOCS + 30);
    assertThat(b.count(target, "category:orphan")).isEqualTo(30);
    assertThat(b.count(target, "title:stale")).isZero();
    Map<String, SolrDocument> copied = b.documents(target, "-category:orphan");
    Map<String, SolrDocument> original = a.documents(SOURCE, "*:*");
    assertThat(copied.keySet()).isEqualTo(original.keySet());
    copied.forEach(
        (id, doc) -> {
          SolrDocument source = original.get(id);
          for (String field : List.of("title", "body", "category", "num", "ts", "tags")) {
            assertThat(doc.getFieldValue(field))
                .as("%s of %s", field, id)
                .isEqualTo(source.getFieldValue(field));
          }
          assertThat(doc.getFieldValue("title_copy_s")).isEqualTo(source.getFieldValue("title"));
          assertThat(doc.getFieldValues("everything")).hasSize(2);
        });
  }

  @Test
  void cleanRemovesDocumentsTheSourceDoesNotHave() throws Exception {
    String target = "cleaned";
    b.create(target, 2, 1);
    b.index(target, concat(staleCopies(0, 100), orphans(25)));

    Map<String, Object> status = b.run(target, remote("clean", "true"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(b.count(target, "*:*")).isEqualTo(SOURCE_DOCS);
    assertThat(b.count(target, "category:orphan")).isZero();
  }

  @Test
  void filtersLimitTheScopeOnBothSides() throws Exception {
    String target = "scoped";
    b.create(target, 4, 1);
    b.index(target, orphans(10));

    Map<String, Object> status =
        b.run(target, remote("fq", "category:cat-1", "q", "num:[0 TO 1999]", "clean", "true"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(b.count(target, "*:*")).isEqualTo(400 + 10);
    assertThat(b.count(target, "category:cat-1")).isEqualTo(400);
    assertThat(b.count(target, "category:orphan")).isEqualTo(10);
  }

  @Test
  void dryRunReportsDifferencesWithoutWriting() throws Exception {
    String target = "compared";
    b.create(target, 3, 1);
    b.index(target, concat(staleCopies(0, 2000), orphans(30)));

    Map<String, Object> status = b.run(target, remote("dryRun", "true"));

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(Cluster.result(status, "missing")).isEqualTo(SOURCE_DOCS - 2000);
    assertThat(Cluster.result(status, "extra")).isEqualTo(30);
    assertThat(b.count(target, "*:*")).isEqualTo(2030);
    assertThat(b.count(target, "title:stale")).isEqualTo(2000);
  }

  @Test
  void reprocessesACollectionInPlace() throws Exception {
    String collection = "inplace";
    a.create(collection, 2, 2);
    a.index(collection, Corpus.documents(0, 500));

    Map<String, Object> status = a.run(collection, "update.chain", "enrich");

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(a.count(collection, "*:*")).isEqualTo(500);
    assertThat(a.count(collection, "title_copy_s:*")).isEqualTo(500);
  }

  @Test
  void rejectsASecondJobOnTheSameCollection() throws Exception {
    String target = "exclusive";
    b.create(target, 1, 1);
    b.reindex(target, start(remote("batchSize", "5", "threads", "1")));
    assertThatThrownBy(() -> b.reindex(target, start(remote())))
        .hasMessageContaining("already running");
    b.reindex(target, "command", "abort");
    assertThat(b.await(target, Duration.ofMinutes(1)).get("state")).isEqualTo("ABORTED");
  }

  @Test
  void abortStopsTheJobAndReleasesTheCollection() throws Exception {
    String target = "aborted";
    b.create(target, 2, 1);
    b.reindex(target, start(remote("batchSize", "5", "threads", "1", "slices", "1")));
    b.reindex(target, "command", "abort");

    Map<String, Object> status = b.await(target, Duration.ofMinutes(1));

    assertThat(status.get("state")).isEqualTo("ABORTED");
    assertThat(status.get("owned")).isEqualTo(false);
    assertThat(b.run(target, remote()).get("state")).isEqualTo("SUCCEEDED");
    assertThat(b.count(target, "*:*")).isEqualTo(SOURCE_DOCS);
  }

  @Test
  void reportsAFailureForAnUnknownSourceCollection() throws Exception {
    String target = "unknown";
    b.create(target, 1, 1);

    Map<String, Object> status =
        b.run(target, "source.zkHost", a.zkHost(), "source.collection", "missing");

    assertThat(status.get("state")).isEqualTo("FAILED");
    assertThat((String) status.get("error")).contains("missing");
  }

  @Test
  void rejectsNestedDocumentsAndMirrorsThemInstead() throws Exception {
    String source = "nested";
    a.create(source, 2, 1);
    a.index(source, IntStream.range(0, 50).mapToObj(ReprocessIT::block).toList());
    String target = "nestedcopy";
    b.create(target, 2, 1);

    Map<String, Object> reprocess =
        b.run(target, "source.zkHost", a.zkHost(), "source.collection", source);
    assertThat(reprocess.get("state")).isEqualTo("FAILED");
    assertThat((String) reprocess.get("error")).contains("nested");

    Map<String, Object> mirror =
        b.run(target, "source.zkHost", a.zkHost(), "source.collection", source, "mode", "mirror");
    assertThat(mirror.get("state")).as("%s", mirror).isEqualTo("SUCCEEDED");
    assertThat(b.count(target, "*:*")).isEqualTo(150);
    assertThat(b.count(target, "{!parent which=\"category:parent\"}category:child")).isEqualTo(50);
  }

  @Test
  void convergesExactlyWhileBothClustersKeepReceivingTheSameWrites() throws Exception {
    String source = "livesource";
    String target = "livetarget";
    a.create(source, 3, 1);
    b.create(target, 2, 2);
    a.index(source, Corpus.documents(0, 4000));
    b.index(target, Corpus.documents(0, 2500));

    DualWriter writer = new DualWriter(a, source, b, target, 4000);
    Thread traffic = Thread.ofPlatform().name("dual-writer").start(writer);
    Map<String, Object> status;
    try {
      status =
          b.run(
              target,
              "source.zkHost",
              a.zkHost(),
              "source.collection",
              source,
              "batchSize",
              "50",
              "threads",
              "2");
    } finally {
      writer.stop();
      traffic.join();
    }
    a.client().commit(source);
    b.client().commit(target);

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(writer.operations()).isGreaterThan(50);
    Map<String, SolrDocument> expected = a.documents(source, "*:*");
    Map<String, SolrDocument> actual = b.documents(target, "*:*");
    assertThat(actual.keySet()).isEqualTo(expected.keySet());
    actual.forEach(
        (id, doc) ->
            assertThat(doc.getFieldValue("title"))
                .as(id)
                .isEqualTo(expected.get(id).getFieldValue("title")));
  }

  private static SolrInputDocument block(int n) {
    SolrInputDocument parent = new SolrInputDocument();
    parent.addField("id", "parent-" + n);
    parent.addField("category", "parent");
    for (int c = 0; c < 2; c++) {
      SolrInputDocument child = new SolrInputDocument();
      child.addField("id", "parent-" + n + "-child-" + c);
      child.addField("category", "child");
      parent.addChildDocument(child);
    }
    return parent;
  }

  private static String[] remote(String... extra) {
    return Stream.concat(
            Stream.of("source.zkHost", a.zkHost(), "source.collection", SOURCE), Stream.of(extra))
        .toArray(String[]::new);
  }

  private static String[] start(String... pairs) {
    return Stream.concat(Stream.of("command", "start"), Stream.of(pairs)).toArray(String[]::new);
  }

  private static List<SolrInputDocument> staleCopies(int from, int to) {
    return IntStream.range(from, to).mapToObj(Corpus::stale).toList();
  }

  private static List<SolrInputDocument> orphans(int count) {
    return IntStream.range(0, count).mapToObj(Corpus::orphan).toList();
  }

  private static List<SolrInputDocument> concat(
      List<SolrInputDocument> first, List<SolrInputDocument> second) {
    return Stream.concat(first.stream(), second.stream()).toList();
  }
}
