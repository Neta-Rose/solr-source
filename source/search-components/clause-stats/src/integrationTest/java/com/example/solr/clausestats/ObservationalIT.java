package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.testing.EmbeddedSolrExtension;
import com.example.solr.testing.FixedWeightQuery;
import com.example.solr.testing.Responses;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TermQuery;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Instrumenting a query must never change what it matches, how it ranks or what it scores. */
class ObservationalIT {

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("clausestats");

  private static final ModifiableSolrParams BOOSTED_DISJUNCTION =
      params(
          "q", "{!bool cache=false should=$c1 should=$c2 should=$c3}",
          "c1", "{!tap tag=alpha v=$q1}",
          "q1", "content:alpha^5",
          "c2", "{!tap tag=beta v=$q2}",
          "q2", "content:beta^2",
          "c3", "{!tap tag=delta v=$q3}",
          "q3", "content:delta^10",
          "rows", "25",
          "fl", "id,score",
          "sort", "score desc, id asc");

  @BeforeAll
  static void index() {
    SOLR.index(Corpus.of(1_000));
  }

  private static List<String> ranking(SolrParams params) {
    return Responses.documents(SOLR.query(params)).stream()
        .map(doc -> doc.getFieldValue("id") + "@" + doc.getFieldValue("score"))
        .toList();
  }

  @ParameterizedTest(name = "exact={0} collect={1}")
  @CsvSource({"true, score", "false, score", "true, count", "false, count"})
  void resultsAndScoresAreIdenticalWithInstrumentation(String exact, String collect) {
    ModifiableSolrParams instrumented =
        new ModifiableSolrParams(BOOSTED_DISJUNCTION)
            .set(ClauseStatsParams.ENABLE, true)
            .set(ClauseStatsParams.EXACT, exact)
            .set(ClauseStatsParams.COLLECT, collect);

    assertThat(ranking(instrumented)).hasSize(25).isEqualTo(ranking(BOOSTED_DISJUNCTION));
  }

  @ParameterizedTest(name = "sort={0}")
  @CsvSource({"'num desc'", "'num asc, score desc'"})
  void fieldSortedResultsAndScoresAreIdenticalWithInstrumentation(String sort) {
    ModifiableSolrParams plain = new ModifiableSolrParams(BOOSTED_DISJUNCTION).set("sort", sort);

    assertThat(ranking(new ModifiableSolrParams(plain).set(ClauseStatsParams.ENABLE, true)))
        .hasSize(25)
        .isEqualTo(ranking(plain));
  }

  @Test
  void theTapWrapperIsInvisibleToScoring() {
    ModifiableSolrParams plain =
        params(
            "q", "{!bool cache=false should=$q1 should=$q3}",
            "q1", "content:alpha^5",
            "q3", "content:delta^10",
            "rows", "25",
            "fl", "id,score",
            "sort", "score desc, id asc");
    ModifiableSolrParams wrapped =
        new ModifiableSolrParams(BOOSTED_DISJUNCTION)
            .set("q", "{!bool cache=false should=$c1 should=$c3}")
            .set("clauseStats", true);

    assertThat(ranking(wrapped)).isEqualTo(ranking(plain));
  }

  @Test
  void exactCountsRefuseAPruningScoreMode() throws Exception {
    SOLR.inRequest(
        params(),
        request -> {
          new ClauseStatsContext(ClauseStatsParams.parse(params()), Optional.empty(), true)
              .installOn(request);
          TapQuery query = tap("t");

          assertThatThrownBy(
                  () -> query.createWeight(request.getSearcher(), ScoreMode.TOP_SCORES, 1f))
              .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(500))
              .hasMessageContaining("clauseStats.exact=true");
          assertThat(query.createWeight(request.getSearcher(), ScoreMode.COMPLETE, 1f))
              .isInstanceOf(TapWeight.class);
          return null;
        });
  }

  @Test
  void inexactCountsAllowAPruningScoreMode() throws Exception {
    SOLR.inRequest(
        params(),
        request -> {
          new ClauseStatsContext(
                  ClauseStatsParams.parse(params(ClauseStatsParams.EXACT, "false")),
                  Optional.empty(),
                  true)
              .installOn(request);

          assertThat(tap("t").createWeight(request.getSearcher(), ScoreMode.TOP_SCORES, 1f))
              .isInstanceOf(TapWeight.class);
          return null;
        });
  }

  @Test
  void anUnselectedTagReturnsTheInnerWeightItself() throws Exception {
    SOLR.inRequest(
        params(),
        request -> {
          new ClauseStatsContext(
                  ClauseStatsParams.parse(params(ClauseStatsParams.TAGS, "content.*")),
                  Optional.empty(),
                  true)
              .installOn(request);
          IndexSearcher searcher = request.getSearcher();
          FixedWeightQuery inner =
              new FixedWeightQuery(new TermQuery(new Term("content", "alpha")));

          assertThat(
                  new TapQuery(inner, "recency", Optional.empty())
                      .createWeight(searcher, ScoreMode.COMPLETE, 1f))
              .isSameAs(inner.weight(searcher));
          assertThat(tap("content.phrase").createWeight(searcher, ScoreMode.COMPLETE, 1f))
              .isInstanceOf(TapWeight.class);
          return null;
        });
  }

  @Test
  void theRequestIsVisibleFromCreateWeight() throws Exception {
    SOLR.inRequest(
        params(),
        request -> {
          ClauseStatsContext context =
              new ClauseStatsContext(ClauseStatsParams.parse(params()), Optional.empty(), true);
          context.installOn(request);
          IndexSearcher searcher = request.getSearcher();

          assertThat(ClauseStatsContext.current()).containsSame(context);
          assertThat(searcher.createWeight(searcher.rewrite(tap("probe")), ScoreMode.COMPLETE, 1f))
              .isInstanceOf(TapWeight.class);
          assertThat(context.snapshot(0).tags()).containsOnlyKeys("probe");
          return null;
        });
  }

  @Test
  void aThreadWithoutARequestSeesNoContext() {
    assertThat(CompletableFuture.supplyAsync(ClauseStatsContext::current).join()).isEmpty();
  }

  private static TapQuery tap(String tag) {
    return new TapQuery(new TermQuery(new Term("content", "alpha")), tag, Optional.empty());
  }
}
