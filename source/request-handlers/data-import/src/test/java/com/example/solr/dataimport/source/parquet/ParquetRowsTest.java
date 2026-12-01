package com.example.solr.dataimport.source.parquet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Set;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrException;
import org.junit.jupiter.api.Test;

class ParquetRowsTest {

  private final ParquetRows rows = new ParquetRows("id", Set.of("file_row_number"));

  @Test
  void readsTypedColumnsAndJsonChildren() throws Exception {
    SolrDocument document =
        read(
            "SELECT 'o1' AS id, 3::INTEGER AS stock, 9.5::DOUBLE AS price, true AS active,"
                + " ['a', 'b'] AS tags, TIMESTAMPTZ '2026-01-02 03:04:05+00' AS created,"
                + " '[{\"id\": \"o1-a\", \"sku\": \"A\"}]'::JSON AS items,"
                + " NULL::VARCHAR AS missing, 0::BIGINT AS file_row_number");

    assertThat(document.getFieldNames())
        .containsExactlyInAnyOrder("id", "stock", "price", "active", "tags", "created", "items");
    assertThat(document.getFieldValue("stock")).isEqualTo(3);
    assertThat(document.getFieldValue("price")).isEqualTo(9.5);
    assertThat(document.getFieldValue("active")).isEqualTo(true);
    assertThat(document.getFieldValue("tags")).isEqualTo(List.of("a", "b"));
    assertThat(document.getFieldValue("created"))
        .isEqualTo(Date.from(Instant.parse("2026-01-02T03:04:05Z")));
    List<?> items = (List<?>) document.getFieldValue("items");
    assertThat(items).singleElement().isInstanceOf(SolrDocument.class);
    assertThat(((SolrDocument) items.get(0)).getFieldValue("sku")).isEqualTo("A");
  }

  @Test
  void aRowWithoutTheUniqueKeyIsRejected() {
    assertThatThrownBy(() -> read("SELECT NULL::VARCHAR AS id, 1 AS stock"))
        .isInstanceOf(SolrException.class)
        .hasMessageContaining("no id");
  }

  private SolrDocument read(String select) throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(select)) {
      result.next();
      return rows.document(result);
    }
  }
}
