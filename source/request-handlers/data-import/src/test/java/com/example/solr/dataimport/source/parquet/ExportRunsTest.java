package com.example.solr.dataimport.source.parquet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import org.apache.solr.common.SolrException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportRunsTest {

  private final DuckDb duckDb = new DuckDb(List.of(), 0);

  @Test
  void latestIsTheNewestRunThatFinished(@TempDir Path root) throws Exception {
    ParquetFiles.writeRun(root, "20261101T020000Z", 10, 2, true);
    ParquetFiles.writeRun(root, "20261102T020000Z", 10, 2, true);
    ParquetFiles.writeRun(root, "20261103T020000Z", 10, 2, false);

    assertThat(ExportRuns.resolve(root + "/{latest}/*/*.parquet", duckDb))
        .isEqualTo(root + "/20261102T020000Z/*/*.parquet");
  }

  @Test
  void aGlobWithoutLatestIsUsedAsGiven(@TempDir Path root) throws Exception {
    assertThat(ExportRuns.resolve(root + "/run/*.parquet", duckDb))
        .isEqualTo(root + "/run/*.parquet");
  }

  @Test
  void noFinishedRunIsAnError(@TempDir Path root) throws Exception {
    ParquetFiles.writeRun(root, "20261103T020000Z", 10, 2, false);

    assertThatThrownBy(() -> ExportRuns.resolve(root + "/{latest}/*/*.parquet", duckDb))
        .isInstanceOf(SolrException.class)
        .hasMessageContaining("No complete export");
  }
}
