package com.example.solr.dataimport.job;

/**
 * Request parameter names. Solr source names are DIH SolrEntityProcessor's, so existing callers
 * work unchanged.
 */
public final class ImportParams {

  public static final String COMMAND = "command";

  public static final String URL = "url";
  public static final String REQUEST_HANDLER = "qt";
  public static final String QUERY = "query";
  public static final String Q = "q";
  public static final String FILTER = "fq";
  public static final String FILTERS = "fqs";
  public static final String FIELD_LIST = "fl";
  public static final String SORT = "sort";
  public static final String TIMEOUT_SECONDS = "timeout";

  public static final String PARQUET = "parquet";
  public static final String WHERE = "where";
  public static final String FILE_PARTITION = "filePartition";
  public static final String FILE_PARTITIONS = "filePartitions";
  public static final String DUCKDB_INIT = "duckdb.init";

  public static final String MAX_DOCS = "maxDocs";
  public static final String PAGE_SIZE = "rows";
  public static final String READERS = "readers";
  public static final String WRITERS = "writers";
  public static final String BATCH_SIZE = "batchSize";
  public static final String RETRIES = "retries";
  public static final String MODE = "mode";
  public static final String CLEAN = "clean";
  public static final String COMMIT = "commit";

  private ImportParams() {}
}
