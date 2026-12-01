package com.example.solr.dataimport.source.parquet;

import com.example.solr.dataimport.job.Retry;
import java.security.AccessController;
import java.security.PrivilegedActionException;
import java.security.PrivilegedExceptionAction;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.duckdb.DuckDBConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One in-process database per {@code duckdb.init} script, shared by every import in this Solr
 * process, so extensions load once; connections are cheap duplicates of it.
 */
public final class DuckDb {

  private static final Logger log = LoggerFactory.getLogger(DuckDb.class);
  private static final Map<List<String>, DuckDBConnection> DATABASES = new HashMap<>();
  private static final String IN_MEMORY = "jdbc:duckdb:";
  private static final String STREAM_RESULTS = "jdbc_stream_results";
  private static final String SINGLE_THREADED = "SET threads = 1";
  private static final String WARM_UP_THREAD = "data-import-duckdb-warm-up";

  private final List<String> init;
  private final int retries;

  public DuckDb(List<String> init, int retries) {
    this.init = List.copyOf(init);
    this.retries = retries;
  }

  @FunctionalInterface
  public interface Query<T> {
    T run(Connection connection) throws SQLException;
  }

  public <T> T query(String description, Query<T> query) throws InterruptedException {
    for (int attempt = 0; ; attempt++) {
      try (Connection connection = connect()) {
        return query.run(connection);
      } catch (SQLException e) {
        if (attempt >= retries) {
          throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, description, e);
        }
        Retry.pause(attempt);
      }
    }
  }

  public Connection connect() throws SQLException {
    return database(init).duplicate();
  }

  public static void warmUpInBackground(List<String> init) {
    Thread warmUp =
        new Thread(
            () -> {
              try {
                database(List.copyOf(init));
                log.info("DuckDB ready");
              } catch (SQLException | RuntimeException e) {
                log.warn("DuckDB warm-up failed; the first Parquet import will try again", e);
              }
            },
            WARM_UP_THREAD);
    warmUp.setDaemon(true);
    warmUp.start();
  }

  @SuppressWarnings("removal")
  private static synchronized DuckDBConnection database(List<String> init) throws SQLException {
    DuckDBConnection database = DATABASES.get(init);
    if (database != null) {
      return database;
    }
    Properties properties = new Properties();
    properties.setProperty(STREAM_RESULTS, "true");
    try {
      // Solr's security manager lets only the policy-granted jars load DuckDB's native library.
      database =
          AccessController.doPrivileged(
              (PrivilegedExceptionAction<DuckDBConnection>)
                  () -> (DuckDBConnection) DriverManager.getConnection(IN_MEMORY, properties));
    } catch (PrivilegedActionException e) {
      throw (SQLException) e.getException();
    }
    try (Statement statement = database.createStatement()) {
      statement.execute(SINGLE_THREADED);
      for (String sql : init) {
        statement.execute(sql);
      }
    } catch (SQLException e) {
      database.close();
      throw e;
    }
    DATABASES.put(init, database);
    return database;
  }
}
