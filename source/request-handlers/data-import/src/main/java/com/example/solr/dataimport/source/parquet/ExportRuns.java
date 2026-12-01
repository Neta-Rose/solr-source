package com.example.solr.dataimport.source.parquet;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;

/**
 * Exports live in {@code <prefix>/<run id>/}, run ids sort by time, and a run is complete once its
 * {@value #COMPLETE_MARKER} file exists.
 */
public final class ExportRuns {

  public static final String LATEST = "{latest}";
  public static final String COMPLETE_MARKER = "_SUCCESS";
  private static final String NEWEST_FILE = "SELECT max(file) FROM glob(?)";

  private ExportRuns() {}

  public static String resolve(String glob, DuckDb duckDb) throws InterruptedException {
    int at = glob.indexOf(LATEST);
    return at < 0 ? glob : glob.replace(LATEST, newestRun(glob.substring(0, at), duckDb));
  }

  private static String newestRun(String prefix, DuckDb duckDb) throws InterruptedException {
    String marker =
        duckDb.query(
            "Finding the newest export under " + prefix,
            connection -> {
              try (PreparedStatement glob = connection.prepareStatement(NEWEST_FILE)) {
                glob.setString(1, prefix + "*/" + COMPLETE_MARKER);
                try (ResultSet rows = glob.executeQuery()) {
                  return rows.next() ? rows.getString(1) : null;
                }
              }
            });
    if (marker == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "No complete export under " + prefix);
    }
    String run = marker.substring(0, marker.length() - COMPLETE_MARKER.length() - 1);
    return run.substring(run.lastIndexOf('/') + 1);
  }
}
