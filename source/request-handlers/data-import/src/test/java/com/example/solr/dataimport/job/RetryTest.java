package com.example.solr.dataimport.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.junit.jupiter.api.Test;

class RetryTest {

  @Property
  void delayDoublesUpToTheCapWithAtMostHalfOfItAsJitter(
      @ForAll @IntRange(min = 0, max = 1000) int attempt, @ForAll long seed) {
    long ceiling = Math.min(Retry.BASE.toMillis() << Math.min(attempt, 16), Retry.CAP.toMillis());

    assertThat(Retry.delayMillis(attempt, new Random(seed))).isBetween(ceiling / 2, ceiling);
  }

  @Test
  void onlyServerSideTimeoutAndThrottlingErrorsAreTransient() {
    assertThat(Retry.isTransient(new java.io.IOException("reset"))).isTrue();
    assertThat(Retry.isTransient(new SolrException(ErrorCode.SERVICE_UNAVAILABLE, ""))).isTrue();
    assertThat(Retry.isTransient(new SolrException(ErrorCode.TOO_MANY_REQUESTS, ""))).isTrue();
    assertThat(Retry.isTransient(new SolrException(ErrorCode.BAD_REQUEST, ""))).isFalse();
    assertThat(Retry.isTransient(new SolrException(ErrorCode.CONFLICT, ""))).isFalse();
  }
}
