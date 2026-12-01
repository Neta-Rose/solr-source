package com.example.solr.dataimport.job;

import static com.example.solr.dataimport.job.ImportParams.BATCH_SIZE;
import static com.example.solr.dataimport.job.ImportParams.CLEAN;
import static com.example.solr.dataimport.job.ImportParams.COMMIT;
import static com.example.solr.dataimport.job.ImportParams.DUCKDB_INIT;
import static com.example.solr.dataimport.job.ImportParams.FIELD_LIST;
import static com.example.solr.dataimport.job.ImportParams.FILE_PARTITION;
import static com.example.solr.dataimport.job.ImportParams.FILE_PARTITIONS;
import static com.example.solr.dataimport.job.ImportParams.FILTER;
import static com.example.solr.dataimport.job.ImportParams.FILTERS;
import static com.example.solr.dataimport.job.ImportParams.MAX_DOCS;
import static com.example.solr.dataimport.job.ImportParams.MODE;
import static com.example.solr.dataimport.job.ImportParams.PAGE_SIZE;
import static com.example.solr.dataimport.job.ImportParams.PARQUET;
import static com.example.solr.dataimport.job.ImportParams.Q;
import static com.example.solr.dataimport.job.ImportParams.QUERY;
import static com.example.solr.dataimport.job.ImportParams.READERS;
import static com.example.solr.dataimport.job.ImportParams.REQUEST_HANDLER;
import static com.example.solr.dataimport.job.ImportParams.RETRIES;
import static com.example.solr.dataimport.job.ImportParams.SORT;
import static com.example.solr.dataimport.job.ImportParams.TIMEOUT_SECONDS;
import static com.example.solr.dataimport.job.ImportParams.URL;
import static com.example.solr.dataimport.job.ImportParams.WHERE;
import static com.example.solr.dataimport.job.ImportParams.WRITERS;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.SolrParams;

public record ImportRequest(SourceSpec source, ImportSettings settings) {

  static final String DEFAULT_REQUEST_HANDLER = "/select";
  static final String MATCH_ALL = "*:*";
  static final String ALL_FIELDS = "*";
  static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);
  static final int DEFAULT_PAGE_SIZE = 1000;
  static final int DEFAULT_THREADS = 4;
  static final int DEFAULT_BATCH_SIZE = 1000;
  static final int DEFAULT_RETRIES = 5;
  static final int MAX_PAGE_OR_BATCH = 100_000;
  static final int MAX_THREADS = 256;
  static final int MAX_RETRIES = 100;

  public sealed interface SourceSpec permits SolrSpec, ParquetSpec {}

  public record SolrSpec(
      String url,
      String requestHandler,
      String query,
      List<String> filters,
      String fieldList,
      Optional<String> sort,
      Duration timeout)
      implements SourceSpec {}

  public record ParquetSpec(
      String glob,
      Optional<String> where,
      int filePartition,
      int filePartitions,
      List<String> duckdbInit)
      implements SourceSpec {}

  public record ImportSettings(
      long maxDocs,
      int pageSize,
      int readers,
      int writers,
      int batchSize,
      int retries,
      Mode mode,
      boolean clean,
      boolean commit) {}

  public enum Mode {
    /** A rejected batch is split until each bad document stands alone; only those fail. */
    STRICT,
    /** A rejected batch fails as a whole. */
    LENIENT
  }

  public static ImportRequest of(SolrParams params) {
    boolean parquet = params.get(PARQUET) != null;
    check(parquet != (params.get(URL) != null), "pass exactly one of url or parquet");
    return new ImportRequest(parquet ? parquetSpec(params) : solrSpec(params), settings(params));
  }

  public static List<String> duckdbInit(SolrParams params) {
    return params == null ? List.of() : values(params, DUCKDB_INIT);
  }

  private static SolrSpec solrSpec(SolrParams params) {
    check(params.get(WHERE) == null, "where filters a Parquet source; use fq for a Solr source");
    int timeoutSeconds = params.getInt(TIMEOUT_SECONDS, (int) DEFAULT_TIMEOUT.toSeconds());
    check(timeoutSeconds > 0, "timeout must be positive");
    return new SolrSpec(
        params.get(URL),
        params.get(REQUEST_HANDLER, DEFAULT_REQUEST_HANDLER),
        params.get(QUERY, params.get(Q, MATCH_ALL)),
        filters(params),
        params.get(FIELD_LIST, ALL_FIELDS),
        Optional.ofNullable(params.get(SORT)),
        Duration.ofSeconds(timeoutSeconds));
  }

  private static ParquetSpec parquetSpec(SolrParams params) {
    check(filters(params).isEmpty(), "fq filters a Solr source; use where for a Parquet source");
    int partition = params.getInt(FILE_PARTITION, 0);
    int partitions = params.getInt(FILE_PARTITIONS, 1);
    check(
        partitions > 0 && partition >= 0 && partition < partitions,
        "filePartition must be between 0 and filePartitions - 1");
    return new ParquetSpec(
        params.get(PARQUET),
        Optional.ofNullable(params.get(WHERE)),
        partition,
        partitions,
        duckdbInit(params));
  }

  private static ImportSettings settings(SolrParams params) {
    ImportSettings settings =
        new ImportSettings(
            params.getLong(MAX_DOCS, Long.MAX_VALUE),
            params.getInt(PAGE_SIZE, DEFAULT_PAGE_SIZE),
            params.getInt(READERS, DEFAULT_THREADS),
            params.getInt(WRITERS, DEFAULT_THREADS),
            params.getInt(BATCH_SIZE, DEFAULT_BATCH_SIZE),
            params.getInt(RETRIES, DEFAULT_RETRIES),
            mode(params.get(MODE, Mode.STRICT.name())),
            params.getBool(CLEAN, false),
            params.getBool(COMMIT, false));
    check(settings.maxDocs() > 0, "maxDocs must be positive");
    checkRange(PAGE_SIZE, settings.pageSize(), 1, MAX_PAGE_OR_BATCH);
    checkRange(BATCH_SIZE, settings.batchSize(), 1, MAX_PAGE_OR_BATCH);
    checkRange(READERS, settings.readers(), 1, MAX_THREADS);
    checkRange(WRITERS, settings.writers(), 1, MAX_THREADS);
    checkRange(RETRIES, settings.retries(), 0, MAX_RETRIES);
    return settings;
  }

  private static List<String> filters(SolrParams params) {
    List<String> repeated = values(params, FILTER);
    if (!repeated.isEmpty()) {
      return repeated;
    }
    return Optional.ofNullable(params.get(FILTERS))
        .map(joined -> Arrays.stream(joined.split(",")).map(String::trim).toList())
        .orElse(List.of());
  }

  private static List<String> values(SolrParams params, String name) {
    return Optional.ofNullable(params.getParams(name)).map(List::of).orElse(List.of());
  }

  private static Mode mode(String value) {
    try {
      return Mode.valueOf(value.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "mode must be strict or lenient");
    }
  }

  private static void checkRange(String name, int value, int min, int max) {
    check(value >= min && value <= max, name + " must be between " + min + " and " + max);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new SolrException(ErrorCode.BAD_REQUEST, message);
    }
  }
}
