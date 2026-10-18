package com.example.solr.clausestats;

import static com.example.solr.clausestats.Fixtures.count;
import static com.example.solr.clausestats.Fixtures.get;
import static com.example.solr.clausestats.Fixtures.keys;
import static com.example.solr.clausestats.Fixtures.score;
import static com.example.solr.clausestats.Fixtures.shard;
import static com.example.solr.clausestats.Fixtures.warnings;
import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.Test;

class ClauseStatsMergerTest {

  private static NamedList<Object> merge(boolean globalStats, ShardStats... shards) {
    ClauseStatsMerger merger =
        new ClauseStatsMerger(ClauseStatsParams.parse(params()), globalStats);
    for (int i = 0; i < shards.length; i++) {
      merger.accept("shard" + i, ShardStatsCodec.encode(shards[i]));
    }
    return merger.report();
  }

  @Test
  void addsCountsAcrossShardsBeforeDerivingShares() {
    NamedList<Object> report =
        merge(true, shard(100, score("t", 10, 10, 10, 1f)), shard(300, score("t", 90, 90, 90, 5f)));

    assertThat(get(report, "totals", "shards")).isEqualTo(2);
    assertThat(get(report, "totals", "matchedDocs")).isEqualTo(400L);
    assertThat(get(report, "tags", "t", "docCount")).isEqualTo(100L);
    assertThat((double) get(report, "tags", "t", "docShare")).isEqualTo(0.25);
    assertThat(get(report, "tags", "t", "scoreMax")).isEqualTo(5f);
  }

  @Test
  void dropsEveryScoreFieldWhenShardsScoreOnDifferentScales() {
    NamedList<Object> report =
        merge(
            false,
            shard(100, score("t", 40, 80, 200, 4f)),
            shard(100, score("t", 40, 80, 200, 4f)));

    assertThat(warnings(report)).contains(Warnings.SCORES_NOT_COMPARABLE);
    assertThat(keys(get(report, "tags", "t")))
        .containsExactly("collected", "basis", "docCount", "docShare");
    assertThat(get(report, "totals", "scoreSum")).isNull();
  }

  @Test
  void keepsScoresAcrossShardsWithGlobalStatistics() {
    NamedList<Object> report =
        merge(
            true, shard(100, score("t", 40, 80, 200, 4f)), shard(100, score("t", 40, 80, 200, 4f)));

    assertThat((double) get(report, "tags", "t", "scoreSum")).isEqualTo(160.0);
  }

  @Test
  void aSingleShardIsComparableWithoutGlobalStatistics() {
    assertThat(warnings(merge(false, shard(100, score("t", 40, 80, 200, 4f))))).isEmpty();
  }

  @Test
  void aTagCountedOnAnyShardIsReportedAsCountOnly() {
    NamedList<Object> report =
        merge(true, shard(100, score("t", 40, 80, 200, 4f)), shard(100, count("t", 30)));

    assertThat(get(report, "tags", "t", "collected")).isEqualTo("count");
    assertThat(get(report, "tags", "t", "docCount")).isEqualTo(70L);
    assertThat(get(report, "tags", "t", "scoreSum")).isNull();
  }

  @Test
  void deduplicatesShardWarnings() {
    ShardStats shard =
        shard(100, true, List.of("tag_in_non_scoring_context:x"), score("t", 1, 1, 1, 1f));

    assertThat(warnings(merge(true, shard, shard))).containsExactly("tag_in_non_scoring_context:x");
  }

  @Test
  void rejectsASecondResponseFromTheSameShard() {
    ClauseStatsMerger merger = new ClauseStatsMerger(ClauseStatsParams.parse(params()), true);
    merger.accept("shard1", ShardStatsCodec.encode(shard(1)));

    assertThatThrownBy(() -> merger.accept("shard1", ShardStatsCodec.encode(shard(1))))
        .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(500))
        .hasMessageContaining("shard1");
  }

  @Test
  void aOneShardMergeMatchesTheSingleNodeReport() {
    ShardStats stats =
        shard(1000, score("content.phrase", 400, 800, 1600, 8f), count("recency", 300));

    assertThat(merge(true, stats).toString())
        .isEqualTo(
            ClauseStatsReport.render(ClauseStatsParams.parse(params()), stats, 1, true).toString());
  }
}
