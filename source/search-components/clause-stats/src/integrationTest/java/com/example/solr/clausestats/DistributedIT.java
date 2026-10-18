package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.example.solr.testing.EmbeddedSolrExtension;
import com.example.solr.testing.SolrCloudExtension;
import com.example.solr.testing.SolrFixture;
import java.util.List;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** A two-shard collection must report exactly what one core holding the same documents reports. */
class DistributedIT {

  private static final int CORPUS = 2_000;
  private static final List<String> TAGS = List.of("content.alpha", "content.beta", "delta");

  @RegisterExtension
  static final SolrCloudExtension CLOUD = SolrCloudExtension.withConfigSet("clausestats", 2);

  @RegisterExtension
  static final EmbeddedSolrExtension SINGLE = EmbeddedSolrExtension.withConfigSet("clausestats");

  @BeforeAll
  static void index() {
    CLOUD.index(Corpus.of(CORPUS));
    SINGLE.index(Corpus.of(CORPUS));
  }

  private static ModifiableSolrParams query(String... extra) {
    ModifiableSolrParams query =
        params(
            "q",
            "{!bool cache=false should=$c1 should=$c2 should=$c3}",
            "c1",
            "{!tap tag=content.alpha v=$q1}",
            "q1",
            "content:alpha^3",
            "c2",
            "{!tap tag=content.beta collect=count v=$q2}",
            "q2",
            "content:beta",
            "c3",
            "{!tap tag=delta v=$q3}",
            "q3",
            "content:delta",
            ClauseStatsParams.ENABLE,
            "true");
    query.add(params(extra));
    return query;
  }

  private static ClauseStatsResponse stats(SolrFixture solr, ModifiableSolrParams params) {
    return ClauseStatsResponse.of(solr.query(params));
  }

  @ParameterizedTest(name = "rows={0} singlePass={1}")
  @CsvSource({"10, false", "0, false", "10, true"})
  void countsAreExactAcrossShards(int rows, boolean singlePass) {
    ClauseStatsResponse cloud =
        stats(
            CLOUD,
            query("rows", String.valueOf(rows), "distrib.singlePass", String.valueOf(singlePass)));

    assertThat(cloud.total("shards")).isEqualTo(2);
    assertThat(cloud.total("matchedDocs")).isEqualTo((long) CORPUS - countOfNeither());
    assertThat(cloud.docCount("content.alpha")).isEqualTo(Corpus.matching(CORPUS, 2));
    assertThat(cloud.docCount("content.beta")).isEqualTo(Corpus.matching(CORPUS, 3));
    assertThat(cloud.docCount("delta")).isEqualTo(Corpus.matching(CORPUS, 7));
    assertThat(cloud.warnings()).isEmpty();
  }

  @Test
  void theDistributedReportMatchesTheSingleCoreReport() {
    ClauseStatsResponse cloud = stats(CLOUD, query("rows", "10"));
    ClauseStatsResponse single = stats(SINGLE, query("rows", "10"));

    assertThat(cloud.tags()).isEqualTo(single.tags()).isEqualTo(TAGS);
    for (String tag : TAGS) {
      assertThat(cloud.docCount(tag)).as(tag).isEqualTo(single.docCount(tag));
      assertThat(cloud.tag(tag, "docShare")).as(tag).isEqualTo(single.tag(tag, "docShare"));
    }
    for (String field : List.of("scoreSum", "scoreMax", "scoreMean", "scoreStddev", "scoreShare")) {
      assertThat(cloud.number("content.alpha", field))
          .as(field)
          .isPositive()
          .isCloseTo(single.number("content.alpha", field), within(1e-4));
    }
    assertThat(cloud.rollup("content").get("docCountSum"))
        .isEqualTo(single.rollup("content").get("docCountSum"));
  }

  @Test
  void samplingEstimatesHoldAcrossShards() {
    ClauseStatsResponse cloud = stats(CLOUD, query("rows", "10", ClauseStatsParams.SAMPLE, "0.2"));
    double trueShare = Corpus.matching(CORPUS, 2) / (double) (CORPUS - countOfNeither());

    assertThat(cloud.total("sampled")).isEqualTo(true);
    assertThat(cloud.number("content.alpha", "docShare")).isCloseTo(trueShare, within(0.05));
  }

  @Test
  void aPureFieldSortDeclinesOnEveryShard() {
    ClauseStatsResponse cloud =
        stats(CLOUD, query("rows", "10", "sort", "id asc", "fl", "id,score"));

    assertThat(cloud.tags()).isEmpty();
    assertThat(cloud.warnings())
        .containsExactly(
            "tag_in_non_scoring_context:content.alpha",
            "tag_in_non_scoring_context:content.beta",
            "tag_in_non_scoring_context:delta");
  }

  private static long countOfNeither() {
    return java.util.stream.IntStream.range(0, CORPUS)
        .filter(i -> i % 2 != 0 && i % 3 != 0 && i % 7 != 0)
        .count();
  }
}
