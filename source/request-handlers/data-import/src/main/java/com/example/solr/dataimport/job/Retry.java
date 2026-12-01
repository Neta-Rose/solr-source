package com.example.solr.dataimport.job;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.apache.solr.common.SolrException;

public final class Retry {

  static final Duration BASE = Duration.ofMillis(200);
  static final Duration CAP = Duration.ofSeconds(30);

  private Retry() {}

  public static void pause(int attempt) throws InterruptedException {
    Thread.sleep(delayMillis(attempt, ThreadLocalRandom.current()));
  }

  public static boolean isTransient(Exception e) {
    if (!(e instanceof SolrException solr)) {
      return true;
    }
    int code = solr.code();
    return code >= 500 || code == 429 || code == 408 || code <= 0;
  }

  static long delayMillis(int attempt, RandomGenerator random) {
    long ceiling = Math.min(BASE.toMillis() << Math.min(Math.max(attempt, 0), 16), CAP.toMillis());
    return random.nextLong(ceiling / 2, ceiling + 1);
  }
}
