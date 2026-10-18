package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.example.solr.testing.EmbeddedSolrExtension;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Every tagged clause's {@code docCount} must equal an equivalent {@code json.facet} count. */
class FacetOracleIT {

  private static final int CORPUS = 2_000;

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("clausestats");

  @BeforeAll
  static void index() {
    SOLR.index(Corpus.of(CORPUS));
  }

  private static ModifiableSolrParams disjunction(Map<String, String> clauses, String... extra) {
    ModifiableSolrParams params = params(extra);
    StringBuilder q = new StringBuilder("{!bool cache=false");
    int i = 0;
    for (Map.Entry<String, String> clause : clauses.entrySet()) {
      q.append(" should=$c").append(i);
      params.set("c" + i, "{!tap tag=" + clause.getKey() + " v=$q" + i + "}");
      params.set("q" + i, clause.getValue());
      i++;
    }
    return params.set("q", q.append('}').toString());
  }

  private static ClauseStatsResponse tapped(ModifiableSolrParams params) {
    return ClauseStatsResponse.of(
        SOLR.query(new ModifiableSolrParams(params).set("clauseStats", true)));
  }

  private static long facetCount(ModifiableSolrParams base, String query) {
    NamedList<Object> response =
        SOLR.query(
            new ModifiableSolrParams(base)
                .set("rows", 0)
                .set("json.facet", "{f:{type:query,q:" + org.noggit.JSONUtil.toJSON(query) + "}}"));
    return ((Number)
            com.example.solr.testing.Responses.section(response, "facets", "f").get("count"))
        .longValue();
  }

  private static void assertMatchesFacets(Map<String, String> clauses, String... extra) {
    ModifiableSolrParams params = disjunction(clauses, extra);
    ClauseStatsResponse stats = tapped(params);

    clauses.forEach(
        (tag, query) ->
            assertThat(stats.docCount(tag)).as(tag).isEqualTo(facetCount(params, query)));
  }

  private static Map<String, String> terms(String... terms) {
    return java.util.Arrays.stream(terms)
        .collect(Collectors.toMap(t -> t, t -> "content:" + t, (a, b) -> a, LinkedHashMap::new));
  }

  @ParameterizedTest(name = "rows={0}")
  @ValueSource(ints = {0, 10, 1000})
  void countsMatchFacetsAtEveryPageSize(int rows) {
    assertMatchesFacets(terms("alpha", "beta", "gamma"), "rows", String.valueOf(rows));
  }

  @Test
  void countsMatchTheAnalyticGroundTruth() {
    ClauseStatsResponse stats = tapped(disjunction(terms("alpha", "beta", "gamma"), "rows", "10"));

    assertThat(stats.docCount("alpha")).isEqualTo(Corpus.matching(CORPUS, 2));
    assertThat(stats.docCount("beta")).isEqualTo(Corpus.matching(CORPUS, 3));
    assertThat(stats.docCount("gamma")).isEqualTo(Corpus.matching(CORPUS, 5));
  }

  @Test
  void clausesMatchingNothingOrEverything() {
    assertMatchesFacets(Map.of("none", "content:nomatch", "all", "content:always"), "rows", "10");
  }

  @Test
  void mixedClauseTypes() {
    assertMatchesFacets(
        Map.of(
            "term", "content:alpha",
            "phrase", "title:\"doc 42\"",
            "range", "num:[0 TO 499]",
            "nested", "(content:beta AND content:gamma)"),
        "rows",
        "10");
  }

  @Test
  void boostsChangeScoresNotCounts() {
    assertMatchesFacets(
        Map.of("boosted", "content:alpha^10", "plain", "content:beta"), "rows", "10");
  }

  @Test
  void countAndScoreModesCountTheSame() {
    ModifiableSolrParams params = disjunction(terms("alpha", "beta"), "rows", "10");
    params.set("c0", "{!tap tag=alpha collect=count v=$q0}");

    ClauseStatsResponse stats = tapped(params);

    assertThat(stats.tag("alpha", "collected")).isEqualTo("count");
    assertThat(stats.tag("alpha", "scoreSum")).isNull();
    assertThat(stats.docCount("alpha")).isEqualTo(facetCount(params, "content:alpha"));
  }

  @ParameterizedTest(name = "{0} clauses")
  @ValueSource(ints = {50, 300})
  void manyClausesIncludingTheBulkScorerPath(int clauses) {
    String[] cycle = {"alpha", "beta", "gamma", "always"};
    Map<String, String> tagged = new LinkedHashMap<>();
    IntStream.range(0, clauses).forEach(i -> tagged.put("c" + i, "content:" + cycle[i % 4]));

    assertMatchesFacets(tagged, "rows", "10");
  }

  @Test
  void sortingByScoreCountsExactly() {
    assertMatchesFacets(terms("alpha", "beta"), "rows", "10", "sort", "score desc");
  }

  @Test
  void filterQueriesNarrowTheCountedSet() {
    assertMatchesFacets(terms("alpha", "beta"), "rows", "10", "fq", "category:cat0");
  }

  @ParameterizedTest(name = "fl={0}")
  @ValueSource(strings = {"id", "id,score"})
  void aPureFieldSortDeclinesRatherThanDoubleCounting(String fl) {
    ClauseStatsResponse stats =
        tapped(disjunction(terms("beta"), "rows", "10", "sort", "num asc", "fl", fl));

    assertThat(stats.tags()).isEmpty();
    assertThat(stats.warnings()).containsExactly("tag_in_non_scoring_context:beta");
  }

  @Test
  void repeatedRequestsDoNotAccumulate() {
    ModifiableSolrParams params = disjunction(terms("alpha"), "rows", "10");

    assertThat(IntStream.range(0, 3).mapToObj(i -> tapped(params).docCount("alpha")))
        .containsOnly(Corpus.matching(CORPUS, 2));
  }

  @Test
  void aQueryResultCacheHitIsReportedRatherThanFabricated() {
    ModifiableSolrParams params =
        params(
            "q", "{!bool should=$c}",
            "c", "{!tap tag=cached v=$inner}",
            "inner", "content:gamma AND category:cat0",
            "rows", "10");

    assertThat(tapped(params).docCount("cached")).isEqualTo(Corpus.matching(CORPUS, 5));

    ClauseStatsResponse repeat = tapped(params);
    assertThat(repeat.tags()).isEmpty();
    assertThat(repeat.warnings()).containsExactly(Warnings.NO_CLAUSES_INSTRUMENTED);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "{!bool cache=false should=$c1 should=$c2}",
        "{!bool cache=false must=$c1 must=$c2}",
        "{!bool cache=false should=$c1 should=$c2 should=$n1 should=$n2 should=$n3 should=$n4}"
      })
  void aSharedTagSumsItsClausesWhateverTheExecutionStrategy(String q) {
    ModifiableSolrParams params =
        params(
            "q", q,
            "c1", "{!tap tag=shared v=$a}",
            "c2", "{!tap tag=shared v=$b}",
            "a", "content:alpha",
            "b", "content:beta",
            "n1", "content:nomatch1",
            "n2", "content:nomatch2",
            "n3", "content:nomatch3",
            "n4", "content:nomatch4",
            "rows", "10");
    ModifiableSolrParams base = new ModifiableSolrParams(params);

    ClauseStatsResponse stats = tapped(params);

    assertThat(stats.docCount("shared"))
        .isEqualTo(facetCount(base, "content:alpha") + facetCount(base, "content:beta"));
  }

  @Test
  void samplingEstimatesCountsAndSharesOfTheWholeResultSet() {
    ClauseStatsResponse stats =
        tapped(disjunction(terms("alpha", "always"), "rows", "10", "clauseStats.sample", "0.1"));

    assertThat(stats.total("sampled")).isEqualTo(true);
    assertThat(stats.docCount("alpha")).isCloseTo(1_000L, within(100L));
    assertThat(stats.number("alpha", "docShare")).isCloseTo(0.5, within(0.05));
    assertThat(stats.number("always", "docShare")).isCloseTo(1.0, within(0.1));
  }
}
