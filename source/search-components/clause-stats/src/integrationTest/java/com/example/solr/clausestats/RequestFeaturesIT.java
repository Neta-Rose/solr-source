package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolrExtension;
import com.example.solr.testing.Responses;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Whatever else a request asks Solr to do, clause statistics are either exact or declined with a
 * reason; never a partial or inflated number.
 */
class RequestFeaturesIT {

  private static final Map<String, String> CLAUSES =
      Map.of("alpha", "content:alpha", "beta", "content:beta");

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("clausestats");

  @BeforeAll
  static void index() {
    List<org.apache.solr.common.SolrInputDocument> corpus = Corpus.of(2_000);
    SOLR.index(corpus.subList(0, 700));
    SOLR.index(corpus.subList(700, 1_400));
    SOLR.index(corpus.subList(1_400, 2_000));
  }

  static Stream<Arguments> requests() {
    return Stream.of(
        exact("relevance"),
        exact("rows=0", "rows", "0"),
        exact("deep page", "start", "1990", "rows", "20"),
        exact("score desc", "sort", "score desc"),
        exact("score asc", "sort", "score asc"),
        exact("score then id", "sort", "score desc, id asc"),
        exact("cursor", "sort", "score desc, id asc", "cursorMark", "*"),
        exact("scores returned", "fl", "id,score"),
        exact("grouping", "group", "true", "group.field", "category", "group.ngroups", "true"),
        exact(
            "grouping, field order inside groups",
            "group",
            "true",
            "group.field",
            "category",
            "group.sort",
            "num asc"),
        exact("highlighting", "hl", "true", "hl.fl", "content"),
        exact("debug", "debugQuery", "true"),
        exact("parallel segments", "multiThreaded", "true"),
        exact("time budget", "timeAllowed", "60000"),
        declined("field sort", RequestSupport.SORT, "sort", "id asc"),
        declined(
            "field sort returning scores",
            RequestSupport.SORT,
            "sort",
            "num asc",
            "fl",
            "id,score"),
        declined("field then score", RequestSupport.SORT, "sort", "num asc, score desc"),
        declined(
            "grouping by field order",
            RequestSupport.SORT,
            "group",
            "true",
            "group.field",
            "category",
            "sort",
            "num asc"),
        declined("collapse", RequestSupport.POST_FILTER, "fq", "{!collapse field=category}"),
        declined(
            "collapse and expand",
            RequestSupport.POST_FILTER,
            "fq",
            "{!collapse field=category}",
            "expand",
            "true"));
  }

  private static Arguments exact(String name, String... params) {
    return Arguments.of(name, Optional.empty(), params);
  }

  private static Arguments declined(String name, String reason, String... params) {
    return Arguments.of(name, Optional.of(reason), params);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("requests")
  void statisticsAreExactOrDeclined(String name, Optional<String> reason, String[] extra) {
    ModifiableSolrParams request = disjunction();
    request.add(params(extra));

    ClauseStatsResponse stats =
        ClauseStatsResponse.of(
            SOLR.query(new ModifiableSolrParams(request).set("clauseStats", true)));

    reason.ifPresentOrElse(
        why -> {
          assertThat(stats.tags()).isEmpty();
          assertThat(stats.warnings()).containsExactly(Warnings.unsupportedRequest(why));
        },
        () -> {
          assertThat(stats.warnings()).isEmpty();
          assertThat(stats.total("matchedDocs"))
              .isEqualTo(Responses.numFound(SOLR.query(disjunction().set("rows", 0))));
          CLAUSES.forEach(
              (tag, query) -> assertThat(stats.docCount(tag)).as(tag).isEqualTo(facetCount(query)));
        });
  }

  private static ModifiableSolrParams disjunction() {
    return params(
        "q", "{!bool cache=false should=$c1 should=$c2}",
        "c1", "{!tap tag=alpha v=$q1}",
        "q1", CLAUSES.get("alpha"),
        "c2", "{!tap tag=beta v=$q2}",
        "q2", CLAUSES.get("beta"),
        "rows", "10");
  }

  private static long facetCount(String query) {
    ModifiableSolrParams facet =
        disjunction()
            .set("rows", 0)
            .set("json.facet", "{f:{type:query,q:" + org.noggit.JSONUtil.toJSON(query) + "}}");
    return ((Number) Responses.section(SOLR.query(facet), "facets", "f").get("count")).longValue();
  }
}
