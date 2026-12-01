package com.example.solr.dataimport.source.parquet;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.dataimport.document.DocumentConverter;
import com.example.solr.dataimport.job.ImportRequest;
import com.example.solr.dataimport.job.ImportRequest.ImportSettings;
import com.example.solr.dataimport.job.ImportRequest.ParquetSpec;
import com.example.solr.dataimport.source.DocumentSource;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParquetSourceTest {

  @TempDir static Path root;

  @BeforeAll
  static void export() throws Exception {
    ParquetFiles.writeRun(root, "20261130T020000Z", 1000, 8, true);
  }

  @Test
  void readsEveryRowExactlyOnceAcrossReaders() throws Exception {
    ParquetSource source = source(0, 1, Optional.empty());

    assertThat(ids(source)).hasSize(1000).doesNotHaveDuplicates();
    assertThat(source.expected()).isEqualTo(1000);
  }

  @Test
  void filePartitionsSplitTheFilesBetweenShardsWithoutOverlap() throws Exception {
    List<Object> first = ids(source(0, 2, Optional.empty()));
    List<Object> second = ids(source(1, 2, Optional.empty()));

    assertThat(first).doesNotContainAnyElementsOf(second);
    assertThat(first.size() + second.size()).isEqualTo(1000);
  }

  @Test
  void whereFiltersOnTypedColumns() throws Exception {
    ParquetSource source = source(0, 1, Optional.of("stock >= 900"));

    assertThat(ids(source)).hasSize(100);
    assertThat(source.expected()).isEqualTo(100);
  }

  private static ParquetSource source(int partition, int partitions, Optional<String> where) {
    ParquetSpec spec =
        new ParquetSpec(root + "/{latest}/*/*.parquet", where, partition, partitions, List.of());
    ImportSettings settings =
        ImportRequest.of(params("parquet", spec.glob(), "readers", "3", "rows", "64")).settings();
    return new ParquetSource(spec, settings, new DocumentConverter(name -> false), "id");
  }

  private static List<Object> ids(DocumentSource source) throws Exception {
    List<Object> ids = new ArrayList<>();
    for (DocumentSource.Partition partition : source.partitions()) {
      partition.read(
          page -> {
            page.forEach(document -> ids.add(document.getFieldValue("id")));
            return true;
          });
    }
    return ids;
  }

  private static ModifiableSolrParams params(String... pairs) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return params;
  }
}
