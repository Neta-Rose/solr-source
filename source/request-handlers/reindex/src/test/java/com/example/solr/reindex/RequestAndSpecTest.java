package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.Test;

class RequestAndSpecTest {

  private static final SourceRegistry REGISTRY = registry(true);

  @Test
  void parsesDefaultsForAnInPlaceReprocess() {
    ReindexRequest request = ReindexRequest.parse(params(), "/reindex", "products", REGISTRY);
    assertThat(request.mode()).isEqualTo(Mode.REPROCESS);
    assertThat(request.source().local()).isTrue();
    assertThat(request.source().collection()).isEqualTo("products");
    assertThat(request.inPlace("products")).isTrue();
    assertThat(request.query()).isEqualTo("*:*");
    assertThat(request.filters()).isEmpty();
    assertThat(request.commitSource()).isTrue();
    assertThat(request.clean()).isFalse();
    assertThat(request.now()).isPositive();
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
            "products",
            REGISTRY);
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
    assertThatThrownBy(() -> parse("mode", "copy")).isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> parse("threads", "0")).isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> parse("batchSize", "100000")).isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> parse("mode", "mirror")).hasMessageContaining("mirror needs a source");
    assertThatThrownBy(() -> parse("clean", "true")).hasMessageContaining("clean");
    assertThatThrownBy(() -> parse("mode", "mirror", "dryRun", "true", "source.collection", "x"))
        .hasMessageContaining("dryRun");
    assertThatThrownBy(() -> parse("leaseSeconds", "5")).isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> parse("source.collection", "../etc"))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> parse("source.handler", "http://evil/x"))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> parse("skipFields", "a b")).isInstanceOf(SolrException.class);
  }

  @Test
  void parsesARepairComparison() {
    ReindexRequest request =
        parse(
            "mode", "repair",
            "source.collection", "src",
            "compare.ignore", "indexed_at, ts",
            "compare.newer", "field(event_ts)",
            "compare.newer", "max(seq_l,0)");
    assertThat(request.mode()).isEqualTo(Mode.REPAIR);
    assertThat(request.comparison().ignored()).containsExactly("indexed_at", "ts");
    assertThat(request.comparison().newer()).containsExactly("field(event_ts)", "max(seq_l,0)");
    assertThat(request.rebuildReplicas()).isFalse();
    assertThat(ReindexRequest.fromMap(request.toMap(), REGISTRY)).isEqualTo(request);
    assertThatThrownBy(() -> parse("mode", "repair")).hasMessageContaining("repair needs a source");
  }

  @Test
  void refusesCredentialsInRequestParameters() {
    assertThatThrownBy(() -> parse("source", "prod", "source.password", "guess"))
        .hasMessageContaining("credentials");
    assertThatThrownBy(() -> parse("source.zkHost", "zk:2181", "source.user", "admin"))
        .hasMessageContaining("credentials");
  }

  @Test
  void refusesAdHocZooKeeperHostsUnlessAllowed() {
    assertThatThrownBy(
            () ->
                ReindexRequest.parse(
                    params("source.zkHost", "attacker:2181"), "/reindex", "c", registry(false)))
        .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(403));
  }

  @Test
  void resolvesNamedSourcesWithTheirConfiguredCredentials() {
    ReindexRequest request =
        ReindexRequest.parse(params("source", "prod"), "/reindex", "c", registry(false));
    assertThat(request.source().zkHost()).contains("zkA:2181/solr");
    assertThat(request.source().credentials())
        .hasValueSatisfying(
            credentials -> {
              assertThat(credentials.user()).isEqualTo("reindexer");
              assertThat(credentials.password()).isEqualTo("s3cret");
              assertThat(credentials.toString()).doesNotContain("s3cret");
            });
    assertThatThrownBy(() -> parse("source", "prod", "source.zkHost", "other:2181"))
        .hasMessageContaining("does not match");
    assertThatThrownBy(() -> parse("source", "unknown")).hasMessageContaining("Unknown");
  }

  @Test
  void requestRoundTripsWithoutTheSourcePassword() {
    ReindexRequest request =
        parse("source", "prod", "source.collection", "src", "update.chain", "enrich", "fq", "a:b");
    Map<String, Object> map = request.toMap();
    assertThat(map.toString()).doesNotContain("s3cret");
    assertThat(request.toString()).doesNotContain("s3cret");
    assertThat(ReindexRequest.fromMap(map, REGISTRY)).isEqualTo(request);
  }

  @Test
  void phaseSpecRoundTripsThroughJson() {
    ReindexRequest request = parse("source.collection", "src", "fq", "a:b", "clean", "true");
    CoreRef core = new CoreRef("http://h:8983/solr", "src_shard1_replica_n1", "h:8983_solr");
    SnapshotRef snapshot = new SnapshotRef(core, "snap", 42L, 3, false, 10);
    PhaseSpec spec =
        new PhaseSpec(
            "job",
            PhaseSpec.Phase.CONVERGE,
            request,
            false,
            List.of(new Plan.SourcePart("shard1", Optional.of("80000000-ffffffff"))),
            Optional.of("tenant_s"),
            Map.of("shard1", snapshot),
            Map.of("shard1", snapshot),
            new Reconcile.Marks(10, true),
            Optional.of("baseline-1"),
            Optional.of(
                PhaseSpec.MirrorStep.planned(99).withBuild("index", "reindex-build.20240101", 7)));
    assertThat(PhaseSpec.fromJson(spec.toJson(), REGISTRY)).isEqualTo(spec);
  }

  @Test
  void phaseSpecRejectsHostileNames() {
    String json =
        new PhaseSpec(
                "job",
                PhaseSpec.Phase.MIRROR_INSTALL,
                parse("source.collection", "src"),
                false,
                List.of(),
                Optional.empty(),
                Map.of(),
                Map.of(),
                new Reconcile.Marks(0, false),
                Optional.empty(),
                Optional.of(
                    PhaseSpec.MirrorStep.planned(0).withBuild("index", "reindex-build.1", 5)))
            .toJson();
    assertThatThrownBy(
            () -> PhaseSpec.fromJson(json.replace("reindex-build.1", "../../x"), REGISTRY))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> PhaseSpec.fromJson(json.replace("\"index\"", "\"tlog\""), REGISTRY))
        .isInstanceOf(SolrException.class);
  }

  @Test
  void scopeKeysIgnoreFilterOrderButNotContentOrTime() {
    ScopeSpec a =
        new ScopeSpec("*:*", List.of("x:1", "y:2"), Optional.empty(), Optional.empty(), 1);
    ScopeSpec b =
        new ScopeSpec("*:*", List.of("y:2", "x:1"), Optional.empty(), Optional.empty(), 1);
    ScopeSpec c = new ScopeSpec("*:*", List.of("y:2"), Optional.of("0-1"), Optional.empty(), 1);
    ScopeSpec later =
        new ScopeSpec("*:*", List.of("x:1", "y:2"), Optional.empty(), Optional.empty(), 2);
    assertThat(a.key()).isEqualTo(b.key());
    assertThat(a.key()).isNotEqualTo(c.key());
    assertThat(a.key()).isNotEqualTo(later.key());
    assertThat(ScopeSpec.readFrom(c.writeTo(new ModifiableSolrParams()))).isEqualTo(c);
    assertThat(c.asQueryParams().get("NOW")).isEqualTo("1");
  }

  @Test
  void settleAndLeaseAreDurations() {
    ReindexRequest request = parse("settleSeconds", "3", "leaseSeconds", "90");
    assertThat(request.settle()).isEqualTo(Duration.ofSeconds(3));
    assertThat(request.lease()).isEqualTo(Duration.ofSeconds(90));
  }

  @Test
  void indexFileNamesCannotEscapeTheirDirectory() {
    Path directory = Path.of("/var/solr/data/index");
    assertThat(Names.resolveIndexFile(directory, "_0.cfs")).isEqualTo(directory.resolve("_0.cfs"));
    assertThat(Names.resolveIndexFile(directory, "segments_4"))
        .isEqualTo(directory.resolve("segments_4"));
    List.of("../solr.xml", "/etc/passwd", "_0/../../x.cfs", "write.lock", "")
        .forEach(
            name ->
                assertThatThrownBy(() -> Names.resolveIndexFile(directory, name))
                    .as(name)
                    .isInstanceOf(SolrException.class));
    assertThat(Names.requireIndexDirectory("index.20240101")).isEqualTo("index.20240101");
    assertThat(Names.installedName("reindex-build.20240101")).isEqualTo("index.20240101");
    assertThatThrownBy(() -> Names.installedName("index.20240101"))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> Names.requireIndexDirectory("tlog")).isInstanceOf(SolrException.class);
  }

  private static ReindexRequest parse(String... pairs) {
    return ReindexRequest.parse(params(pairs), "/reindex", "c", REGISTRY);
  }

  private static SourceRegistry registry(boolean allowAdHoc) {
    NamedList<Object> prod = new NamedList<>();
    prod.add("zkHost", "zkA:2181/solr");
    prod.add("user", "reindexer");
    prod.add("password", "s3cret");
    NamedList<Object> sources = new NamedList<>();
    sources.add("prod", prod);
    NamedList<Object> args = new NamedList<>();
    args.add(SourceRegistry.SOURCES, sources);
    args.add(SourceRegistry.ALLOW_AD_HOC, Boolean.toString(allowAdHoc));
    return SourceRegistry.from(args);
  }

  private static SolrParams params(String... pairs) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return params;
  }
}
