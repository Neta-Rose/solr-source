package com.example.solr.dataimport.job;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class ImportProgress {

  public static final String DIH_EXPECTED = "Total Documents Expected";
  public static final String DIH_PROCESSED = "Total Documents Processed";
  public static final String DIH_FETCHED = "Rows Fetched";
  public static final String DIH_FAILED = "Documents Failed";
  public static final String DIH_ELAPSED = "Time Elapsed";
  public static final String DIH_RATE = "Docs Per Second";

  public static final String STATE = "state";
  public static final String EXPECTED = "expected";
  public static final String FETCHED = "fetched";
  public static final String WRITTEN = "written";
  public static final String FAILED = "failed";
  public static final String RETRIES = "retries";
  public static final String STARTED_AT = "startedAt";
  public static final String FINISHED_AT = "finishedAt";
  public static final String ELAPSED_MS = "elapsedMs";
  public static final String DOCS_PER_SECOND = "docsPerSecond";
  public static final String ERROR = "error";

  public enum State {
    RUNNING,
    COMPLETED,
    COMPLETED_WITH_FAILURES,
    FAILED,
    ABORTED
  }

  public record Failure(String id, String reason) {}

  static final int MAX_KEPT_FAILURES = 100_000;

  private final Clock clock;
  private final Instant started;
  private final AtomicLong expected = new AtomicLong(-1);
  private final LongAdder fetched = new LongAdder();
  private final LongAdder written = new LongAdder();
  private final LongAdder failed = new LongAdder();
  private final LongAdder retries = new LongAdder();
  private final AtomicInteger keptFailures = new AtomicInteger();
  private final ConcurrentLinkedQueue<Failure> failures = new ConcurrentLinkedQueue<>();
  private volatile State state = State.RUNNING;
  private volatile Instant finished;
  private volatile String error = "";

  public ImportProgress() {
    this(Clock.systemUTC());
  }

  ImportProgress(Clock clock) {
    this.clock = clock;
    this.started = clock.instant();
  }

  public void expected(long count) {
    expected.set(count);
  }

  public void fetched(long count) {
    fetched.add(count);
  }

  public void written(long count) {
    written.add(count);
  }

  public void retried() {
    retries.increment();
  }

  public void failed(String id, String reason) {
    failed.increment();
    if (keptFailures.incrementAndGet() <= MAX_KEPT_FAILURES) {
      failures.add(new Failure(id, reason));
    }
  }

  public boolean running() {
    return state == State.RUNNING;
  }

  public State state() {
    return state;
  }

  public long failedCount() {
    return failed.sum();
  }

  public List<Failure> failures() {
    return new ArrayList<>(failures);
  }

  void finish(State finalState, String message) {
    error = message;
    finished = clock.instant();
    state = finalState;
  }

  public Map<String, Object> dihStatusMessages() {
    Map<String, Object> messages = new LinkedHashMap<>();
    messages.put(DIH_EXPECTED, expected.get());
    messages.put(DIH_PROCESSED, written.sum());
    messages.put(DIH_FETCHED, fetched.sum());
    messages.put(DIH_FAILED, failed.sum());
    messages.put(DIH_ELAPSED, elapsedText());
    messages.put(DIH_RATE, String.format(Locale.ROOT, "%.0f", docsPerSecond()));
    return messages;
  }

  public Map<String, Object> progress() {
    Map<String, Object> progress = new LinkedHashMap<>();
    progress.put(STATE, state.name());
    progress.put(EXPECTED, expected.get());
    progress.put(FETCHED, fetched.sum());
    progress.put(WRITTEN, written.sum());
    progress.put(FAILED, failed.sum());
    progress.put(RETRIES, retries.sum());
    progress.put(STARTED_AT, started.toString());
    progress.put(ELAPSED_MS, elapsed().toMillis());
    progress.put(DOCS_PER_SECOND, Math.round(docsPerSecond()));
    if (finished != null) {
      progress.put(FINISHED_AT, finished.toString());
    }
    if (!error.isEmpty()) {
      progress.put(ERROR, error);
    }
    return progress;
  }

  public String summary() {
    return switch (state) {
      case RUNNING -> "";
      case COMPLETED -> "Indexing completed. Added/Updated: " + written.sum() + " documents.";
      case COMPLETED_WITH_FAILURES ->
          "Indexing completed with failures. Added/Updated: "
              + written.sum()
              + ", failed: "
              + failed.sum();
      case FAILED -> "Indexing failed. " + error;
      case ABORTED -> "Indexing aborted.";
    };
  }

  private Duration elapsed() {
    return Duration.between(started, finished == null ? clock.instant() : finished);
  }

  private double docsPerSecond() {
    return written.sum() * 1000.0 / Math.max(1, elapsed().toMillis());
  }

  private String elapsedText() {
    Duration duration = elapsed();
    return String.format(
        Locale.ROOT,
        "%d:%d:%d.%03d",
        duration.toHours(),
        duration.toMinutesPart(),
        duration.toSecondsPart(),
        duration.toMillisPart());
  }
}
