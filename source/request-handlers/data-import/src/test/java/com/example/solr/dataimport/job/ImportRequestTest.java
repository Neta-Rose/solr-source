package com.example.solr.dataimport.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.dataimport.job.ImportRequest.Mode;
import com.example.solr.dataimport.job.ImportRequest.ParquetSpec;
import com.example.solr.dataimport.job.ImportRequest.SolrSpec;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.Test;

class ImportRequestTest {

  @Test
  void solrSourceUsesSolrEntityProcessorNamesAndDefaults() {
    ImportRequest request =
        ImportRequest.of(params("url", "http://solr:8983/solr/products_shard1"));

    assertThat(request.source())
        .isEqualTo(
            new SolrSpec(
                "http://solr:8983/solr/products_shard1",
                "/select",
                "*:*",
                List.of(),
                "*",
                Optional.empty(),
                Duration.ofMinutes(5)));
    assertThat(request.settings().maxDocs()).isEqualTo(Long.MAX_VALUE);
    assertThat(request.settings().mode()).isEqualTo(Mode.STRICT);
    assertThat(request.settings().pageSize()).isEqualTo(1000);
  }

  @Test
  void repeatedFqWinsOverCommaSeparatedFqs() {
    ModifiableSolrParams params = params("url", "u", "fqs", "a:1, b:2");
    assertThat(((SolrSpec) ImportRequest.of(params).source()).filters())
        .containsExactly("a:1", "b:2");

    params.add("fq", "c:3");
    assertThat(((SolrSpec) ImportRequest.of(params).source()).filters()).containsExactly("c:3");
  }

  @Test
  void parquetSourceCarriesItsFilePartitionAndDuckDbInit() {
    ModifiableSolrParams params =
        params("parquet", "s3://b/{latest}/*.parquet", "filePartition", "1", "filePartitions", "2");
    params.add("duckdb.init", "LOAD httpfs");
    params.add("duckdb.init", "SET s3_region='x'");
    params.set("where", "price > 1");

    assertThat(ImportRequest.of(params).source())
        .isEqualTo(
            new ParquetSpec(
                "s3://b/{latest}/*.parquet",
                Optional.of("price > 1"),
                1,
                2,
                List.of("LOAD httpfs", "SET s3_region='x'")));
  }

  @Test
  void rejectsAmbiguousOrMismatchedSources() {
    assertRejected(params(), "exactly one of url or parquet");
    assertRejected(params("url", "u", "parquet", "p"), "exactly one of url or parquet");
    assertRejected(params("url", "u", "where", "x > 1"), "use fq for a Solr source");
    assertRejected(params("parquet", "p", "fq", "a:1"), "use where for a Parquet source");
  }

  @Test
  void rejectsOutOfRangeSettings() {
    assertRejected(params("url", "u", "maxDocs", "0"), "maxDocs");
    assertRejected(params("url", "u", "readers", "0"), "readers");
    assertRejected(params("url", "u", "writers", "257"), "writers");
    assertRejected(params("url", "u", "rows", "100001"), "rows");
    assertRejected(params("url", "u", "retries", "-1"), "retries");
    assertRejected(params("url", "u", "mode", "loose"), "strict or lenient");
    assertRejected(
        params("parquet", "p", "filePartition", "2", "filePartitions", "2"), "filePartition");
  }

  private static void assertRejected(ModifiableSolrParams params, String message) {
    assertThatThrownBy(() -> ImportRequest.of(params))
        .isInstanceOf(SolrException.class)
        .hasMessageContaining(message);
  }

  private static ModifiableSolrParams params(String... pairs) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return params;
  }
}
