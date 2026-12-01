package com.example.solr.dataimport.source.parquet;

import java.io.IOException;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.noggit.ObjectBuilder;

/**
 * A row is one root document: a typed column per field (lists for multi-valued fields) and a JSON
 * column per child label.
 */
final class ParquetRows {

  private static final String JSON_TYPE = "JSON";

  private final String uniqueKey;
  private final Set<String> skippedColumns;

  ParquetRows(String uniqueKey, Set<String> skippedColumns) {
    this.uniqueKey = uniqueKey;
    this.skippedColumns = skippedColumns;
  }

  SolrDocument document(ResultSet row) throws SQLException {
    ResultSetMetaData columns = row.getMetaData();
    SolrDocument document = new SolrDocument();
    for (int column = 1; column <= columns.getColumnCount(); column++) {
      String name = columns.getColumnLabel(column);
      Object value = row.getObject(column);
      if (value != null && !skippedColumns.contains(name)) {
        boolean json = JSON_TYPE.equals(columns.getColumnTypeName(column));
        document.setField(name, json ? children(value.toString()) : fieldValue(value));
      }
    }
    if (document.getFieldValue(uniqueKey) == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "A Parquet row has no " + uniqueKey);
    }
    return document;
  }

  private static Object fieldValue(Object value) throws SQLException {
    if (value instanceof Array array) {
      List<Object> values = new ArrayList<>();
      for (Object element : (Object[]) array.getArray()) {
        values.add(fieldValue(element));
      }
      return values;
    }
    if (value instanceof OffsetDateTime time) {
      return Date.from(time.toInstant());
    }
    if (value instanceof LocalDateTime time) {
      return Date.from(time.toInstant(ZoneOffset.UTC));
    }
    return value;
  }

  private static Object children(String json) {
    try {
      return fromJson(ObjectBuilder.fromJSON(json));
    } catch (IOException e) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "A Parquet JSON column is not JSON", e);
    }
  }

  private static Object fromJson(Object value) {
    if (value instanceof Map<?, ?> fields) {
      SolrDocument document = new SolrDocument();
      fields.forEach((name, child) -> document.setField(String.valueOf(name), fromJson(child)));
      return document;
    }
    if (value instanceof Collection<?> values) {
      return values.stream()
          .map(ParquetRows::fromJson)
          .collect(Collectors.toCollection(ArrayList::new));
    }
    return value;
  }
}
