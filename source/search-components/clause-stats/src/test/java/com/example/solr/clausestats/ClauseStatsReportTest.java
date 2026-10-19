package com.example.solr.clausestats;

import static com.example.solr.clausestats.Fixtures.count;
import static com.example.solr.clausestats.Fixtures.get;
import static com.example.solr.clausestats.Fixtures.keys;
import static com.example.solr.clausestats.Fixtures.score;
import static com.example.solr.clausestats.Fixtures.shard;
import static com.example.solr.clausestats.Fixtures.warnings;
import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ClauseStatsReportTest {

  private static NamedList<Object> render(ShardStats stats, String... requestParams) {
    return ClauseStatsReport.render(ClauseStatsParams.parse(params(requestParams)), stats, 1, true);
  }

  @Nested
  class Shares {

    @Test
    void docSharesMayExceedOneWhenClausesOverlap() {
      NamedList<Object> report =
          render(shard(1000, score("a", 700, 700, 700, 1f), score("b", 600, 600, 600, 1f)));

      assertThat((double) get(report, "tags", "a", "docShare")).isEqualTo(0.7);
      assertThat((double) get(report, "tags", "b", "docShare")).isEqualTo(0.6);
    }

    @Test
    void scoreSharesAreRelativeToTheTotalTappedScore() {
      NamedList<Object> report =
          render(shard(100, score("a", 50, 300, 2000, 9f), score("b", 50, 100, 400, 4f)));

      assertThat((double) get(report, "tags", "a", "scoreShare")).isEqualTo(0.75);
      assertThat((double) get(report, "totals", "scoreSum")).isEqualTo(400.0);
    }

    @Test
    void countOnlyTagsKeepTheirDocShareButCarryNoScores() {
      NamedList<Object> report = render(shard(1000, count("recency", 300)));

      assertThat(get(report, "tags", "recency", "collected")).isEqualTo("count");
      assertThat((double) get(report, "tags", "recency", "docShare")).isEqualTo(0.3);
      assertThat(get(report, "tags", "recency", "scoreSum")).isNull();
    }
  }

  @Nested
  class Moments {

    @Test
    void meanAndStddevComeFromRunningSums() {
      NamedList<Object> report = render(shard(80, score("t", 8, 40.0, 232.0, 9f)));

      assertThat((double) get(report, "tags", "t", "scoreMean")).isEqualTo(5.0);
      assertThat((double) get(report, "tags", "t", "scoreStddev")).isCloseTo(2.0, within(1e-9));
    }

    @Test
    void cancellationClampsToZeroInsteadOfNaN() {
      NamedList<Object> report = render(shard(10, score("t", 3, 3.0, 2.9999999, 1f)));

      assertThat((double) get(report, "tags", "t", "scoreStddev")).isZero();
    }

    @Test
    void zeroMatchesDoNotDivideByZero() {
      NamedList<Object> report = render(shard(10, score("empty", 0, 0, 0, 0f)));

      assertThat((double) get(report, "tags", "empty", "docShare")).isZero();
      assertThat((double) get(report, "tags", "empty", "scoreMean")).isZero();
    }
  }

  @Nested
  class Rollup {

    @Test
    void sumsEachDottedGroupOverItsSubtree() {
      NamedList<Object> report =
          render(
              shard(
                  1000,
                  score("content.phrase", 400, 800, 1600, 8f),
                  count("content.terms", 300),
                  score("recency", 200, 400, 800, 4f)));

      assertThat(get(report, "rollup", "content", "docCountSum")).isEqualTo(700L);
      assertThat((double) get(report, "rollup", "content", "scoreSum")).isEqualTo(800.0);
      assertThat(get(report, "rollup", "recency")).isNull();
    }

    @Test
    void aBareGroupTagRollsIntoItsOwnGroup() {
      NamedList<Object> report =
          render(
              shard(
                  100, score("content", 10, 10, 10, 1f), score("content.phrase", 20, 20, 20, 1f)));

      assertThat(get(report, "rollup", "content", "docCountSum")).isEqualTo(30L);
    }

    @Test
    void everyAncestorOfANestedTagGetsAnEntry() {
      NamedList<?> rollup =
          (NamedList<?>) get(render(shard(100, score("a.b.c", 10, 10, 10, 1f))), "rollup");

      assertThat(keys(rollup)).containsExactly("a", "a.b");
    }

    @Test
    void canBeDisabled() {
      NamedList<Object> report =
          render(
              shard(100, score("content.phrase", 10, 10, 10, 1f)),
              ClauseStatsParams.ROLLUP,
              "false");

      assertThat(report.get("rollup")).isNull();
    }
  }

  @Nested
  class Warnings {

    @Test
    void anEmptyTagMapOverMatchesSuggestsACacheHit() {
      assertThat(warnings(render(shard(500))))
          .contains(com.example.solr.clausestats.Warnings.NO_CLAUSES_INSTRUMENTED);
    }

    @Test
    void anEmptyResultSetIsNotSuspicious() {
      assertThat(warnings(render(shard(0)))).isEmpty();
    }

    @Test
    void aNonScoringContextExplainsTheEmptiness() {
      ShardStats stats = shard(500, true, List.of("tag_in_non_scoring_context:x"));

      assertThat(warnings(render(stats))).containsExactly("tag_in_non_scoring_context:x");
    }

    @Test
    void inexactCountsAreFlaggedAsLowerBounds() {
      NamedList<Object> report = render(shard(100, false, List.of(), score("t", 1, 1, 1, 1f)));

      assertThat(get(report, "totals", "exact")).isEqualTo(false);
      assertThat(warnings(report))
          .contains(com.example.solr.clausestats.Warnings.COUNTS_ARE_LOWER_BOUNDS);
    }
  }
}
