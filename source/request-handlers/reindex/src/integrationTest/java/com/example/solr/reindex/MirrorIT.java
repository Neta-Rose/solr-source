package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.stream.IntStream;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.cloud.CompositeIdRouter;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Slice;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MirrorIT {

  private static final int SOURCE_DOCS = 2500;
  private static final String SOURCE = "src";

  private static Cluster a;
  private static Cluster b;

  @BeforeAll
  static void start() throws Exception {
    a = Cluster.start(2);
    b = Cluster.start(2);
    a.create(SOURCE, 3, 1);
    a.index(SOURCE, Corpus.documents(0, SOURCE_DOCS / 2));
    a.index(SOURCE, Corpus.documents(SOURCE_DOCS / 2, SOURCE_DOCS));
    a.deleteByQuery(SOURCE, "num:[0 TO 99]");
  }

  @AfterEach
  void leavesNothingBehind() throws Exception {
    a.assertNoLeftovers();
    b.assertNoLeftovers();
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
  void copiesWholeShardsIntoTheSameLayout() throws Exception {
    String target = "same";
    b.create(target, 3, 2);

    Map<String, Object> status = mirror(target);

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    long expected = SOURCE_DOCS - 100;
    assertThat(b.count(target, "*:*")).isEqualTo(expected);
    Map<String, SolrDocument> copied = b.documents(target, "*:*");
    Map<String, SolrDocument> original = a.documents(SOURCE, "*:*");
    assertThat(copied.keySet()).isEqualTo(original.keySet());
    copied.forEach(
        (id, doc) ->
            assertThat(doc.getFieldValue("title"))
                .isEqualTo(original.get(id).getFieldValue("title")));
    assertThat(readOnly(target)).isFalse();
    assertEveryReplicaHolds(target, expected);
  }

  @Test
  void filtersAndReshardsWithoutAnalysis() throws Exception {
    String target = "resharded";
    b.create(target, 2, 1);

    Map<String, Object> status = mirror(target, "fq", "category:cat-2");

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    long expected = a.count(SOURCE, "category:cat-2");
    assertThat(b.count(target, "*:*")).isEqualTo(expected);
    assertThat(b.count(target, "category:cat-2")).isEqualTo(expected);
    assertDocumentsLiveInTheirOwnShard(target);
    assertThat(readOnly(target)).isFalse();
  }

  @Test
  void abortDuringTheBuildLeavesAnEmptyWritableTarget() throws Exception {
    String target = "abortedmirror";
    b.create(target, 2, 2);
    b.reindex(
        target,
        "command",
        "start",
        "mode",
        "mirror",
        "source.zkHost",
        a.zkHost(),
        "source.collection",
        SOURCE,
        "threads",
        "1");
    Instant deadline = Instant.now().plus(Duration.ofMinutes(1));
    while (!"build".equals(b.status(target).get("phase"))) {
      assertThat(Instant.now()).isBefore(deadline);
      Thread.sleep(10);
    }
    b.reindex(target, "command", "abort");

    Map<String, Object> status = b.await(target, Duration.ofMinutes(1));

    assertThat(status.get("state")).as("%s", status).isIn("ABORTED", "SUCCEEDED");
    assertThat(readOnly(target)).isFalse();
    if ("ABORTED".equals(status.get("state"))) {
      assertThat(b.count(target, "*:*")).isZero();
    }
  }

  @Test
  void refusesANonEmptyTargetAndLeavesItUntouched() throws Exception {
    String target = "occupied";
    b.create(target, 2, 2);
    b.index(target, IntStream.range(0, 40).mapToObj(Corpus::orphan).toList());

    Map<String, Object> status = mirror(target);

    assertThat(status.get("state")).isEqualTo("FAILED");
    assertThat((String) status.get("error")).contains("empty target");
    assertThat(b.count(target, "*:*")).isEqualTo(40);
    assertThat(readOnly(target)).isFalse();
  }

  @Test
  void refusesADifferentSchemaBeforeStarting() throws Exception {
    String target = "mismatch";
    b.uploadVariant(
        "variant", "<field name=\"extra\" type=\"string\" indexed=\"true\" stored=\"true\"/>");
    b.create(target, "variant", 1, 1);

    assertThatThrownBy(() -> mirror(target)).hasMessageContaining("identical schemas");
    assertThat(b.status(target).get("state")).isEqualTo("IDLE");
    assertThat(readOnly(target)).isFalse();
  }

  @Test
  void refusesASourceWithoutTheHandlerBeforeStarting() throws Exception {
    String target = "unreachable";
    b.create(target, 1, 1);

    assertThatThrownBy(() -> mirror(target, "source.handler", "/missing"))
        .hasMessageContaining("did not answer");
    assertThat(b.status(target).get("state")).isEqualTo("IDLE");
    assertThat(readOnly(target)).isFalse();
  }

  @Test
  void refusesTargetsWithNonNrtReplicas() throws Exception {
    String target = "tlogs";
    b.createWithTlogReplicas(target, 1, 2);

    assertThatThrownBy(() -> mirror(target)).hasMessageContaining("NRT");
    assertThat(readOnly(target)).isFalse();
  }

  private Map<String, Object> mirror(String target, String... extra) throws Exception {
    String[] pairs = new String[6 + extra.length];
    System.arraycopy(
        new String[] {"mode", "mirror", "source.zkHost", a.zkHost(), "source.collection", SOURCE},
        0,
        pairs,
        0,
        6);
    System.arraycopy(extra, 0, pairs, 6, extra.length);
    return b.run(target, pairs);
  }

  private static boolean readOnly(String collection) {
    return b.state(collection).isReadOnly();
  }

  private static void assertEveryReplicaHolds(String collection, long expected) throws Exception {
    DocCollection state = b.state(collection);
    long total = 0;
    for (Slice slice : state.getActiveSlices()) {
      long perShard = -1;
      for (var replica : slice.getReplicas()) {
        ModifiableSolrParams params = new ModifiableSolrParams();
        params.set("q", "*:*");
        params.set("rows", 0);
        params.set("distrib", false);
        long found;
        try (var client = new HttpJettySolrClient.Builder(replica.getBaseUrl()).build()) {
          found = client.query(replica.getCoreName(), params).getResults().getNumFound();
        }
        if (perShard < 0) {
          perShard = found;
        }
        assertThat(found).as("replica %s", replica.getCoreName()).isEqualTo(perShard);
      }
      total += perShard;
    }
    assertThat(total).isEqualTo(expected);
  }

  private static void assertDocumentsLiveInTheirOwnShard(String collection) throws Exception {
    DocCollection state = b.state(collection);
    CompositeIdRouter router = new CompositeIdRouter();
    for (Slice slice : state.getActiveSlices()) {
      var replica = slice.getLeader();
      ModifiableSolrParams params = new ModifiableSolrParams();
      params.set("q", "*:*");
      params.set("rows", 100_000);
      params.set("fl", "id");
      params.set("distrib", false);
      try (var client = new HttpJettySolrClient.Builder(replica.getBaseUrl()).build()) {
        client
            .query(replica.getCoreName(), params)
            .getResults()
            .forEach(
                doc -> {
                  String id = (String) doc.getFieldValue("id");
                  assertThat(slice.getRange().includes(router.sliceHash(id, null, null, null)))
                      .as("%s in %s", id, slice.getName())
                      .isTrue();
                });
      }
    }
  }
}
