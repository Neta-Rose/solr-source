package com.example.solr.dataimport.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.dataimport.job.ImportProgress.State;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ImportProgressTest {

  private final MutableClock clock = new MutableClock(Instant.parse("2026-11-30T10:00:00Z"));

  @Test
  void rendersDihStatusMessagesThatExistingCallersParse() {
    ImportProgress progress = new ImportProgress(clock);
    progress.expected(1000);
    progress.fetched(600);
    progress.written(500);
    progress.failed("doc-1", "bad value");
    clock.advance(Duration.ofSeconds(2));

    assertThat(progress.dihStatusMessages())
        .containsEntry("Total Documents Expected", 1000L)
        .containsEntry("Total Documents Processed", 500L)
        .containsEntry("Rows Fetched", 600L)
        .containsEntry("Documents Failed", 1L)
        .containsEntry("Time Elapsed", "0:0:2.000")
        .containsEntry("Docs Per Second", "250");
  }

  @Test
  void progressReportsTheFinalStateAndFreezesElapsedTime() {
    ImportProgress progress = new ImportProgress(clock);
    progress.written(10);
    clock.advance(Duration.ofSeconds(1));
    progress.finish(State.COMPLETED, "");
    clock.advance(Duration.ofMinutes(5));

    assertThat(progress.progress())
        .containsEntry("state", "COMPLETED")
        .containsEntry("elapsedMs", 1000L)
        .containsEntry("finishedAt", "2026-11-30T10:00:01Z")
        .doesNotContainKey("error");
    assertThat(progress.summary()).isEqualTo("Indexing completed. Added/Updated: 10 documents.");
  }

  @Test
  void countsEveryFailureButKeepsABoundedList() {
    ImportProgress progress = new ImportProgress(clock);
    IntStream.rangeClosed(0, ImportProgress.MAX_KEPT_FAILURES)
        .forEach(i -> progress.failed("doc-" + i, "rejected"));

    assertThat(progress.failedCount()).isEqualTo(ImportProgress.MAX_KEPT_FAILURES + 1L);
    assertThat(progress.failures()).hasSize(ImportProgress.MAX_KEPT_FAILURES);
  }

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }
  }
}
