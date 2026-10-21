package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.junit.jupiter.api.Test;

class RequestAndSpecTest {

  @Test
  void parsesDefaultsForAnInPlaceReprocess() {
    ReindexRequest request = ReindexRequest.parse(params(), "/reindex", "products");
    assertThat(request.mode()).isEqualTo(Mode.REPROCESS);
    assertThat(request.source().local()).isTrue();
    assertThat(request.source().collection()).isEqualTo("products");
    assertThat(request.inPlace("products")).isTrue();
    assertThat(request.query()).isEqualTo("*:*");
    assertThat(request.filters()).isEmpty();
    assertThat(request.commitSource()).isTrue();
    assertThat(request.clean()).isFalse();
  }

  @Test
  void parsesARemoteScopedRequest() {
    ReindexRequest request =
        ReindexRequest.parse(
            params(
                "source.zkHost", "zk1:2181,zk2:2181/solr",
                "source.collection", "products",
                "fq", "category:book",
                "q", "title:x",
                "mode", "MIRROR",
                "threads", "8"),
            "/reindex",
            "products");
    assertThat(request.mode()).isEqualTo(Mode.MIRROR);
    assertThat(request.source().zkServers()).containsExactly("zk1:2181", "zk2:2181");
    assertThat(request.source().zkChroot()).contains("/solr");
    assertThat(request.inPlace("products")).isFalse();
    assertThat(request.filters()).containsExactly("category:book");
    assertThat(request.threads()).isEqualTo(8);
    assertThat(request.slices()).isEqualTo(8);
  }

  @Test
  void rejectsInvalidRequests() {
    assertThatThrownBy(() -> ReindexRequest.parse(params("mode", "copy"), "/r", "c"))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> ReindexRequest.parse(params("threads", "0"), "/r", "c"))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> ReindexRequest.parse(params("mode", "mirror"), "/r", "c"))
        .hasMessageContaining("mirror needs a source");
    assertThatThrownBy(
            () ->
                ReindexRequest.parse(
                    params("mode", "mirror", "dryRun", "true", "source.collection", "x"),
                    "/r",
                    "c"))
        .hasMessageContaining("dryRun");
    assertThatThrownBy(() -> ReindexRequest.parse(params("leaseSeconds", "5"), "/r", "c"))
        .isInstanceOf(SolrException.class);
  }

  @Test
  void requestRoundTripsWithoutTheSourcePassword() {
    ReindexRequest request =
        ReindexRequest.parse(
            params(
                "source.zkHost", "zk:2181",
                "source.collection", "src",
                "source.user", "reindexer",
                "source.password", "secret",
                "update.chain", "enrich",
                "fq", "a:b",
                "clean", "true"),
            "/reindex",
            "dst");
    Map<String, Object> map = request.toMap();
    assertThat(map.toString()).doesNotContain("secret");
    ReindexRequest restored = ReindexRequest.fromMap(map, params("source.password", "local"));
    assertThat(restored.source().password()).contains("local");
    assertThat(restored)
        .usingRecursiveComparison()
        .ignoringFields("source.password")
        .isEqualTo(request);
  }

  @Test
  void phaseSpecRoundTripsThroughJson() {
    ReindexRequest request =
        ReindexRequest.parse(params("source.collection", "src", "fq", "a:b"), "/reindex", "dst");
    CoreRef core = new CoreRef("http://h:8983/solr", "src_shard1_replica_n1", "h:8983_solr");
    SnapshotRef snapshot = new SnapshotRef(core, "snap", 42L, 3, false);
    PhaseSpec spec =
        new PhaseSpec(
            "job",
            PhaseSpec.Phase.SWEEP,
            request,
            List.of(new Plan.SourcePart("shard1", Optional.of("80000000-ffffffff"))),
            Optional.of("tenant_s"),
            Map.of("shard1", snapshot),
            Map.of("shard1", snapshot),
            new Reconcile.Marks(10, 20, false),
            Optional.of("index.1"),
            7);
    PhaseSpec restored = PhaseSpec.fromJson(spec.toJson(), new ModifiableSolrParams());
    assertThat(restored).usingRecursiveComparison().isEqualTo(spec);
  }

  @Test
  void scopeKeysIgnoreFilterOrderButNotContent() {
    ScopeSpec a = new ScopeSpec("*:*", List.of("x:1", "y:2"), Optional.empty(), Optional.empty());
    ScopeSpec b = new ScopeSpec("*:*", List.of("y:2", "x:1"), Optional.empty(), Optional.empty());
    ScopeSpec c = new ScopeSpec("*:*", List.of("y:2"), Optional.of("0-1"), Optional.empty());
    assertThat(a.key()).isEqualTo(b.key());
    assertThat(a.key()).isNotEqualTo(c.key());
    assertThat(ScopeSpec.readFrom(c.writeTo(new ModifiableSolrParams()))).isEqualTo(c);
  }

  @Test
  void settleAndLeaseAreDurations() {
    ReindexRequest request =
        ReindexRequest.parse(params("settleSeconds", "3", "leaseSeconds", "90"), "/r", "c");
    assertThat(request.settle()).isEqualTo(Duration.ofSeconds(3));
    assertThat(request.lease()).isEqualTo(Duration.ofSeconds(90));
  }

  private static SolrParams params(String... pairs) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return params;
  }
}
