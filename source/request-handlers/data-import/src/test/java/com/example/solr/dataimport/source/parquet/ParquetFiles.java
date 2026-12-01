package com.example.solr.dataimport.source.parquet;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/** Writes Parquet exports laid out the way {@code sa coll export-parquet} writes them. */
final class ParquetFiles {

  private ParquetFiles() {}

  /** {@code count} products in {@code files} files under {@code <root>/<run>/_bucket=N/}. */
  static Path writeRun(Path root, String run, int count, int files, boolean complete)
      throws Exception {
    Path dir = root.resolve(run);
    Files.createDirectories(dir);
    try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
        Statement statement = connection.createStatement()) {
      statement.execute(
          "COPY (SELECT 'p' || lpad(i::VARCHAR, 5, '0') AS id, i::INTEGER AS stock,"
              + " ['t' || (i % 3)::VARCHAR] AS tags, i % "
              + files
              + " AS _bucket FROM range("
              + count
              + ") r(i)) TO '"
              + dir
              + "' (FORMAT parquet, PARTITION_BY (_bucket))");
    }
    if (complete) {
      Files.writeString(dir.resolve(ExportRuns.COMPLETE_MARKER), "roots\n" + count + "\n");
    }
    return dir;
  }
}
