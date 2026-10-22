package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class DigestTest {

  @Test
  void comparesNewerKeysLexicographically() {
    assertThat(digest(2.0, 1.0).compareNewer(digest(1.0, 9.0))).isPositive();
    assertThat(digest(1.0, 1.0).compareNewer(digest(1.0, 2.0))).isNegative();
    assertThat(digest(1.0, 2.0).compareNewer(digest(1.0, 2.0))).isZero();
    assertThat(digest(Double.NEGATIVE_INFINITY).compareNewer(digest(0.0))).isNegative();
    assertThat(digest().compareNewer(digest())).isZero();
  }

  @Test
  void comparesOnlyRequestedFieldsMinusIgnoredOnes() {
    Comparison all = new Comparison(List.of(), List.of("indexed_at"), List.of());
    Comparison some = new Comparison(List.of("title", "body"), List.of("body"), List.of());
    assertThat(all.compares("title")).isTrue();
    assertThat(all.compares("indexed_at")).isFalse();
    assertThat(some.compares("title")).isTrue();
    assertThat(some.compares("body")).isFalse();
    assertThat(some.compares("tags")).isFalse();
  }

  private static Digester.Digest digest(Double... newer) {
    return new Digester.Digest(0, List.of(newer), 0);
  }
}
