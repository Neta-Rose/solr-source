package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.Test;

class ClauseStatsParamsTest {

  @Test
  void defaultsToExactScoringOfEveryTagWithRollup() {
    ClauseStatsParams params = ClauseStatsParams.parse(params());

    assertThat(params.collect()).isEqualTo(CollectMode.SCORE);
    assertThat(params.tags()).isSameAs(TagSelector.ALL);
    assertThat(params.exact()).isTrue();
    assertThat(params.rollup()).isTrue();
  }

  @Test
  void forwardsOnlyTheParametersThatWereGiven() {
    ModifiableSolrParams shard = new ModifiableSolrParams();

    ClauseStatsParams.forward(
        params(ClauseStatsParams.TAGS, "content.*", ClauseStatsParams.EXACT, "false", "q", "*:*"),
        shard);

    assertThat(shard.getParameterNames())
        .containsExactlyInAnyOrder(
            ClauseStatsParams.ENABLE, ClauseStatsParams.TAGS, ClauseStatsParams.EXACT);
    assertThat(shard.getBool(ClauseStatsParams.ENABLE)).isTrue();
  }
}
