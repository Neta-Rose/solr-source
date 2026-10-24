package com.example.solr.reindex;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

final class Sleeps {

  private static final Duration TICK = Duration.ofMillis(200);

  private Sleeps() {}

  static void sleep(Duration duration) {
    try {
      TimeUnit.NANOSECONDS.sleep(duration.toNanos());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("Interrupted");
    }
  }

  static void sleep(Duration duration, Cancellation cancellation) {
    Instant end = Instant.now().plus(duration);
    while (Instant.now().isBefore(end)) {
      cancellation.throwIfCancelled();
      Duration left = Duration.between(Instant.now(), end);
      sleep(left.compareTo(TICK) < 0 ? left : TICK);
    }
    cancellation.throwIfCancelled();
  }
}
