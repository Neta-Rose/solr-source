package com.example.solr.clausestats;

import static com.example.solr.testing.Documents.doc;
import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.testing.EmbeddedSolrExtension;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TapQParserIT {

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("clausestats");

  @BeforeAll
  static void index() {
    SOLR.index(
        IntStream.range(0, 30)
            .mapToObj(
                i ->
                    doc(
                        "id",
                        String.valueOf(i),
                        "content",
                        i % 2 == 0 ? "alpha beta" : "gamma",
                        "category",
                        "cat" + i % 3,
                        "num",
                        i))
            .toList());
  }

  private static ClauseStatsResponse stats(String... params) {
    return ClauseStatsResponse.of(
        SOLR.query(params(params).set(ClauseStatsParams.ENABLE, true).set("rows", 0)));
  }

  private static void assertBadRequest(ModifiableSolrParams params) {
    assertThatThrownBy(() -> SOLR.query(params))
        .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(400));
  }

  @Nested
  class Syntax {

    @Test
    void parameterReference() {
      assertThat(
              stats(
                      "q",
                      "{!bool cache=false should=$c}",
                      "c",
                      "{!tap tag=alpha v=$inner}",
                      "inner",
                      "content:alpha")
                  .docCount("alpha"))
          .isEqualTo(15);
    }

    @Test
    void trailingQueryText() {
      assertThat(
              stats("q", "{!bool cache=false should=$c}", "c", "{!tap tag=alpha}content:alpha")
                  .docCount("alpha"))
          .isEqualTo(15);
    }

    @Test
    void jsonQueryDsl() {
      ClauseStatsResponse stats =
          stats(
              "json",
              """
              {"query": {"bool": {"should": [
                {"tap": {"tag": "content.phrase", "query": "content:\\"alpha beta\\""}},
                {"tap": {"tag": "content.terms", "collect": "count", "query": "content:(alpha OR gamma)"}}
              ]}}}
              """);

      assertThat(stats.docCount("content.phrase")).isEqualTo(15);
      assertThat(stats.tag("content.terms", "collected")).isEqualTo("count");
      assertThat(stats.tag("content.terms", "scoreSum")).isNull();
    }

    @Test
    void nestedJsonQueryDsl() {
      ClauseStatsResponse stats =
          stats(
              "json",
              """
              {"query": {"bool": {"should": [
                {"bool": {"should": [{"tap": {"tag": "content.terms.common", "query": "content:alpha"}}]}},
                {"bool": {
                  "must": [{"tap": {"tag": "recency.window", "query": "num:[0 TO 9999]"}}],
                  "should": [{"tap": {"tag": "recency.boost", "query": "category:cat0"}}]}}
              ]}}}
              """);

      assertThat(stats.docCount("content.terms.common")).isEqualTo(15);
      assertThat(stats.docCount("recency.window")).isEqualTo(30);
      assertThat(stats.docCount("recency.boost")).isEqualTo(10);
    }

    @Test
    void defTypeSelectsTheInnerParser() {
      assertThat(
              stats(
                      "q", "{!bool cache=false should=$c}",
                      "c", "{!tap tag=viaDismax defType=dismax qf=content v=$inner}",
                      "inner", "alpha")
                  .docCount("viaDismax"))
          .isEqualTo(15);
    }
  }

  @Nested
  class CollectModes {

    @Test
    void aClauseOverrideBeatsTheRequestDefault() {
      ClauseStatsResponse stats =
          stats(
              "q",
              "{!bool cache=false should=$c1 should=$c2}",
              "c1",
              "{!tap tag=cheap collect=count v=$q1}",
              "q1",
              "content:alpha",
              "c2",
              "{!tap tag=full v=$q2}",
              "q2",
              "content:gamma",
              ClauseStatsParams.COLLECT,
              "score");

      assertThat(stats.tag("cheap", "collected")).isEqualTo("count");
      assertThat(stats.tag("cheap", "scoreSum")).isNull();
      assertThat(stats.tag("full", "collected")).isEqualTo("score");
      assertThat(stats.tag("full", "scoreSum")).isNotNull();
    }

    @Test
    void theRequestDefaultAppliesWithoutAnOverride() {
      assertThat(
              stats(
                      "q",
                      "{!bool cache=false should=$c}",
                      "c",
                      "{!tap tag=t v=$q1}",
                      "q1",
                      "content:alpha",
                      ClauseStatsParams.COLLECT,
                      "count")
                  .tag("t", "collected"))
          .isEqualTo("count");
    }

    @Test
    void clausesSharingATagButNotAModeReportCount() {
      ClauseStatsResponse stats =
          stats(
              "q", "{!bool cache=false should=$c1 should=$c2}",
              "c1", "{!tap tag=shared collect=count v=$q1}",
              "q1", "content:alpha",
              "c2", "{!tap tag=shared v=$q2}",
              "q2", "content:gamma");

      assertThat(stats.tag("shared", "collected")).isEqualTo("count");
      assertThat(stats.docCount("shared")).isEqualTo(30);
    }
  }

  @Nested
  class Validation {

    @ParameterizedTest
    @ValueSource(
        strings = {"{!tap v=$q1}", "{!tap tag='has space' v=$q1}", "{!tap tag='a/b' v=$q1}"})
    void rejectsMissingOrMalformedTagsEvenWhenDisabled(String clause) {
      assertBadRequest(params("q", "{!bool should=$c}", "c", clause, "q1", "content:alpha"));
    }

    @Test
    void rejectsAnUnknownCollectMode() {
      assertBadRequest(
          params(
              "q",
              "{!bool should=$c}",
              "c",
              "{!tap tag=t collect=bogus v=$q1}",
              "q1",
              "content:alpha"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0.5", "1.5"})
    void rejectsSampleRatesOutsideTheUnitInterval(String rate) {
      assertBadRequest(
          params(
              "q",
              "{!bool should=$c}",
              "c",
              "{!tap tag=t v=$q1}",
              "q1",
              "content:alpha",
              ClauseStatsParams.ENABLE,
              "true",
              ClauseStatsParams.SAMPLE,
              rate));
    }
  }

  @Nested
  class Selection {

    @Test
    void unselectedTagsAreNotInstrumented() {
      ClauseStatsResponse stats =
          stats(
              "q",
              "{!bool cache=false should=$c1 should=$c2 should=$c3}",
              "c1",
              "{!tap tag=content.phrase v=$q1}",
              "q1",
              "content:alpha",
              "c2",
              "{!tap tag=content.terms v=$q2}",
              "q2",
              "content:beta",
              "c3",
              "{!tap tag=recency v=$q3}",
              "q3",
              "content:gamma",
              ClauseStatsParams.TAGS,
              "content.*");

      assertThat(stats.tags()).containsExactly("content.phrase", "content.terms");
    }

    @Test
    void aSubtreeIncludesItsRoot() {
      ClauseStatsResponse stats =
          stats(
              "q",
              "{!bool cache=false should=$c1 should=$c2}",
              "c1",
              "{!tap tag=content v=$q1}",
              "q1",
              "content:alpha",
              "c2",
              "{!tap tag=content.terms v=$q2}",
              "q2",
              "content:beta",
              ClauseStatsParams.TAGS,
              "content.**");

      assertThat(stats.tags()).containsExactly("content", "content.terms");
    }

    @Test
    void aTagInAFilterQueryIsReportedAsNonScoring() {
      ClauseStatsResponse stats = stats("q", "*:*", "fq", "{!tap tag=filtered}content:alpha");

      assertThat(stats.tags()).isEmpty();
      assertThat(stats.warnings()).containsExactly("tag_in_non_scoring_context:filtered");
    }

    @Test
    void thereIsNoSectionUnlessRequested() {
      assertThat(
              SOLR.query(
                      params(
                          "q",
                          "{!bool should=$c}",
                          "c",
                          "{!tap tag=t v=$q1}",
                          "q1",
                          "content:alpha"))
                  .get("clauseStats"))
          .isNull();
    }
  }

  @Test
  void documentedResponseShape() {
    ClauseStatsResponse stats =
        stats(
            "q",
            "{!bool cache=false should=$c1 should=$c2 should=$c3}",
            "c1",
            "{!tap tag=content.phrase v=$p1}",
            "p1",
            "content:\"alpha beta\"",
            "c2",
            "{!tap tag=content.terms collect=count v=$p2}",
            "p2",
            "content:(alpha OR beta OR gamma)",
            "c3",
            "{!tap tag=recency v=$p3}",
            "p3",
            "num:[0 TO 10]",
            ClauseStatsParams.TAGS,
            "content.**,recency");

    assertThat(stats.tags()).containsExactly("content.phrase", "content.terms", "recency");
    assertThat(stats.total("matchedDocs")).isEqualTo(30L);
    assertThat(stats.total("shards")).isEqualTo(1);
    assertThat(stats.total("exact")).isEqualTo(true);
    assertThat(stats.total("sampled")).isEqualTo(false);
    assertThat(stats.docCount("content.terms")).isEqualTo(30);
    assertThat(stats.docCount("recency")).isEqualTo(11);
    assertThat(stats.rollup("content").get("docCountSum")).isEqualTo(45L);
    assertThat(stats.rollup("recency")).isNull();
    assertThat(stats.warnings()).isEmpty();
  }
}
