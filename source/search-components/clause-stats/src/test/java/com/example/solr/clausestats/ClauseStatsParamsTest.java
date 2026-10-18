package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClauseStatsParamsTest {

  @Test
  void defaultsToExactScoringOfEveryTagWithRollup() {
    ClauseStatsParams params = ClauseStatsParams.parse(params());

    assertThat(params.collect()).isEqualTo(CollectMode.SCORE);
    assertThat(params.tags()).isSameAs(TagSelector.ALL);
    assertThat(params.exact()).isTrue();
    assertThat(params.rollup()).isTrue();
    assertThat(params.sampling()).isFalse();
  }

  @Test
  void samplingScalesByTheQuantizedThreshold() {
    ClauseStatsParams params = ClauseStatsParams.parse(params(ClauseStatsParams.SAMPLE, "0.1"));

    assertThat(params.sampling()).isTrue();
    assertThat(params.extrapolationFactor()).isEqualTo(10.0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "-0.5", "1.5", "NaN", "0.00001"})
  void rejectsSampleRatesOutsideTheSupportedRange(String rate) {
    assertThatThrownBy(() -> ClauseStatsParams.parse(params(ClauseStatsParams.SAMPLE, rate)))
        .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(400));
  }

  @Test
  void forwardsOnlyTheParametersThatWereGiven() {
    ModifiableSolrParams shard = new ModifiableSolrParams();

    ClauseStatsParams.forward(
        params(ClauseStatsParams.TAGS, "content.*", ClauseStatsParams.SAMPLE, "0.5", "q", "*:*"),
        shard);

    assertThat(shard.getParameterNames())
        .containsExactlyInAnyOrder(
            ClauseStatsParams.ENABLE, ClauseStatsParams.TAGS, ClauseStatsParams.SAMPLE);
    assertThat(shard.getBool(ClauseStatsParams.ENABLE)).isTrue();
  }
}
