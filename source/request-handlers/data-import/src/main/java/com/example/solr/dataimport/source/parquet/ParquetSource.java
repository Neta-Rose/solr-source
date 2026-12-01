package com.example.solr.dataimport.source.parquet;

import com.example.solr.dataimport.document.DocumentConverter;
import com.example.solr.dataimport.job.ImportRequest.ImportSettings;
import com.example.solr.dataimport.job.ImportRequest.ParquetSpec;
import com.example.solr.dataimport.job.Retry;
import com.example.solr.dataimport.source.DocumentSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;

/**
 * Reads this shard's share of the matching files, spread over the readers. After a failure a reader
 * resumes the file at the row after the last page it handed over.
 */
public final class ParquetSource implements DocumentSource {

  private static final String ROW_NUMBER = "file_row_number";
  private static final String LIST_FILES = "SELECT file FROM glob(?) ORDER BY file";
  private static final String MATCH_ALL = "true";

  private final ParquetSpec spec;
  private final ImportSettings settings;
  private final DocumentConverter converter;
  private final ParquetRows rows;
  private final DuckDb duckDb;
  private List<String> files;

  public ParquetSource(
      ParquetSpec spec, ImportSettings settings, DocumentConverter converter, String uniqueKey) {
    this.spec = spec;
    this.settings = settings;
    this.converter = converter;
    this.rows = new ParquetRows(uniqueKey, Set.of(ROW_NUMBER));
    this.duckDb = new DuckDb(spec.duckdbInit(), settings.retries());
  }

  @Override
  public List<Partition> partitions() throws InterruptedException {
    List<String> mine = files();
    int slices = Math.min(settings.readers(), mine.size());
    return IntStream.range(0, slices)
        .mapToObj(slice -> (Partition) new FileReader(everyNth(mine, slice, slices)))
        .toList();
  }

  @Override
  public long expected() throws InterruptedException {
    String files = files().stream().map(ParquetSource::quote).collect(Collectors.joining(", "));
    String sql =
        String.format(
            Locale.ROOT,
            "SELECT count(*) FROM read_parquet([%s], hive_partitioning = false) WHERE %s",
            files,
            where());
    return duckDb.query(
        "Counting " + spec.glob(),
        connection -> {
          try (Statement statement = connection.createStatement();
              ResultSet count = statement.executeQuery(sql)) {
            count.next();
            return count.getLong(1);
          }
        });
  }

  @Override
  public void close() {}

  private synchronized List<String> files() throws InterruptedException {
    if (files == null) {
      String glob = ExportRuns.resolve(spec.glob(), duckDb);
      List<String> all = duckDb.query("Listing " + glob, connection -> list(connection, glob));
      if (all.isEmpty()) {
        throw new SolrException(ErrorCode.BAD_REQUEST, "No Parquet files match " + glob);
      }
      files = everyNth(all, spec.filePartition(), spec.filePartitions());
    }
    return files;
  }

  private static List<String> list(Connection connection, String glob) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(LIST_FILES)) {
      statement.setString(1, glob);
      List<String> found = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          found.add(result.getString(1));
        }
      }
      return found;
    }
  }

  private final class FileReader implements Partition {

    private final List<String> files;

    FileReader(List<String> files) {
      this.files = files;
    }

    @Override
    public void read(PageConsumer consumer) throws InterruptedException {
      for (String file : files) {
        if (!read(file, consumer)) {
          return;
        }
      }
    }

    private boolean read(String file, PageConsumer consumer) throws InterruptedException {
      long next = 0;
      for (int attempt = 0; ; attempt++) {
        try (Connection connection = duckDb.connect();
            PreparedStatement statement = connection.prepareStatement(selectFrom(file))) {
          statement.setLong(1, next);
          try (ResultSet result = statement.executeQuery()) {
            int rowNumber = result.findColumn(ROW_NUMBER);
            List<SolrInputDocument> page = new ArrayList<>(settings.pageSize());
            long pageEnd = next;
            while (result.next()) {
              pageEnd = result.getLong(rowNumber) + 1;
              page.add(converter.convert(rows.document(result)));
              if (page.size() == settings.pageSize()) {
                if (!consumer.accept(page)) {
                  return false;
                }
                next = pageEnd;
                attempt = 0;
                page = new ArrayList<>(settings.pageSize());
              }
            }
            return page.isEmpty() || consumer.accept(page);
          }
        } catch (SQLException e) {
          if (attempt >= settings.retries()) {
            throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, "Reading " + file, e);
          }
          Retry.pause(attempt);
        }
      }
    }
  }

  private String selectFrom(String file) {
    return String.format(
        Locale.ROOT,
        "SELECT * FROM read_parquet(%s, file_row_number = true, hive_partitioning = false)"
            + " WHERE file_row_number >= ? AND (%s) LIMIT %d",
        quote(file),
        where(),
        settings.maxDocs());
  }

  private String where() {
    return spec.where().orElse(MATCH_ALL);
  }

  private static List<String> everyNth(List<String> items, int offset, int step) {
    return IntStream.range(0, items.size())
        .filter(index -> index % step == offset)
        .mapToObj(items::get)
        .toList();
  }

  private static String quote(String text) {
    return "'" + text.replace("'", "''") + "'";
  }
}
