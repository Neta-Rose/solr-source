package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.reindex.ReindexRequest.Mode;
import com.example.solr.reindex.cluster.Clusters.Credentials;
import com.example.solr.reindex.cluster.Clusters.Source;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.junit.jupiter.api.Test;

class ReindexRequestTest {

  private static final Source PROD =
      new Source(Optional.of("zk1:2181/solr"), Optional.of(new Credentials("u", "p")));

  @Test
  void defaultsToReprocessingEverything() {
    ReindexRequest request = ReindexRequest.of(params());

    assertThat(request.mode()).isEqualTo(Mode.REPROCESS);
    assertThat(request.query()).isEqualTo("*:*");
    assertThat(request.scoped()).isFalse();
    assertThat(request.batchSize()).isEqualTo(1000);
    assertThat(request.sourceCollection("target")).isEqualTo("target");
  }

  @Test
  void parsesARepairWindow() {
    ReindexRequest request =
        ReindexRequest.of(
            params(
                "mode", "Repair",
                "fq", "ts:[A TO B]",
                "fq", "type:x",
                "compare.newer", "field(seq_l)",
                "compare.ignore", "indexed_at"));

    assertThat(request.mode()).isEqualTo(Mode.REPAIR);
    assertThat(request.filters()).containsExactly("ts:[A TO B]", "type:x");
    assertThat(request.newer()).containsExactly("field(seq_l)");
    assertThat(request.ignored()).containsExactly("indexed_at");
    assertThat(request.scoped()).isTrue();
  }

  @Test
  void survivesTheRoundTripThroughItsStoredForm() {
    ReindexRequest request = ReindexRequest.of(params("mode", "repair", "fq", "a:1", "fq", "b:2"));

    assertThat(ReindexRequest.fromMap(request.toMap()).filters()).containsExactly("a:1", "b:2");
  }

  @Test
  void rejectsInvalidRequests() {
    assertThatThrownBy(() -> ReindexRequest.of(params("mode", "copy")))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> ReindexRequest.of(params("batchSize", "0")))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> ReindexRequest.of(params("mode", "mirror", "compare.ignore", "x")))
        .isInstanceOf(SolrException.class);
  }

  @Test
  void resolvesNamedAndAdHocSources() {
    Map<String, Source> configured = Map.of("prod", PROD);

    assertThat(ReindexRequest.of(params("source", "prod")).source(configured, false))
        .isEqualTo(PROD);
    assertThat(ReindexRequest.of(params()).source(configured, false)).isEqualTo(Source.LOCAL);
    assertThat(
            ReindexRequest.of(params("source.zkHost", "zk9:2181"))
                .source(configured, true)
                .zkHost())
        .contains("zk9:2181");
    assertThatThrownBy(
            () -> ReindexRequest.of(params("source.zkHost", "zk9:2181")).source(configured, false))
        .isInstanceOf(SolrException.class);
    assertThatThrownBy(() -> ReindexRequest.of(params("source", "nope")).source(configured, true))
        .isInstanceOf(SolrException.class);
  }

  private static SolrParams params(String... pairs) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return params;
  }
}
