package com.example.solr.clausestats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.solr.common.SolrException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class CollectModeTest {

  @ParameterizedTest
  @CsvSource({"count, COUNT", "SCORE, SCORE", "' Score ', SCORE"})
  void parsesCaseInsensitively(String value, CollectMode expected) {
    assertThat(CollectMode.parse(value)).isEqualTo(expected);
  }

  @Test
  void rejectsUnknownModesAsBadRequest() {
    assertThatThrownBy(() -> CollectMode.parse("bogus"))
        .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(400));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = " ")
  void blankOverrideMeansNoOverride(String value) {
    assertThat(CollectMode.parseOptional(value)).isEmpty();
  }

  @Test
  void combiningDowngradesToCountUnlessBothScore() {
    assertThat(CollectMode.SCORE.and(CollectMode.SCORE)).isEqualTo(CollectMode.SCORE);
    assertThat(CollectMode.SCORE.and(CollectMode.COUNT)).isEqualTo(CollectMode.COUNT);
    assertThat(CollectMode.COUNT.and(CollectMode.SCORE)).isEqualTo(CollectMode.COUNT);
  }
}
