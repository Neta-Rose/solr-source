package com.example.solr.clausestats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.stream.IntStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SamplingTest {

  private static final int CORPUS = 500_000;

  @Property
  void selectionIsAPureFunctionOfTheDocId(
      @ForAll int doc, @ForAll @IntRange(max = Sampling.SCALE) int threshold) {
    assertThat(Sampling.selects(doc, threshold)).isEqualTo(Sampling.selects(doc, threshold));
  }

  @Property
  void selectionIsMonotoneInTheThreshold(
      @ForAll int doc, @ForAll @IntRange(max = Sampling.SCALE - 1) int threshold) {
    if (Sampling.selects(doc, threshold)) {
      assertThat(Sampling.selects(doc, threshold + 1)).isTrue();
    }
  }

  @Property
  void fullAndEmptyThresholdsAreExact(@ForAll int doc) {
    assertThat(Sampling.selects(doc, Sampling.SCALE)).isTrue();
    assertThat(Sampling.selects(doc, 0)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(floats = {0.5f, 0.25f, 0.1f, 0.05f, 0.02f, 0.01f})
  void extrapolatedCountsStayWithinThreePercent(float rate) {
    int threshold = Sampling.thresholdFor(rate);
    long sampled =
        IntStream.range(0, CORPUS).filter(doc -> Sampling.selects(doc, threshold)).count();

    assertThat(sampled / (double) rate).isCloseTo(CORPUS, within(CORPUS * 0.03));
  }

  @org.junit.jupiter.api.Test
  void selectionDoesNotFollowIndexOrder() {
    int threshold = Sampling.thresholdFor(0.5f);
    long flips =
        IntStream.range(1, 10_000)
            .filter(doc -> Sampling.selects(doc, threshold) != Sampling.selects(doc - 1, threshold))
            .count();

    assertThat(flips).isGreaterThan(4_000);
  }
}
