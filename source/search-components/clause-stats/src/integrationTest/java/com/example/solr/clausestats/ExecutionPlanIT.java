package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolrExtension;
import java.util.List;
import java.util.Optional;
import org.apache.lucene.search.Query;
import org.apache.solr.handler.component.QueryComponent;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.handler.component.SearchComponent;
import org.apache.solr.response.SolrQueryResponse;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Relevance-sorted requests are counted inside the main search; every other request leaves the main
 * search untouched and is counted by one dedicated pass afterwards.
 */
class ExecutionPlanIT {

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("clausestats");

  @ParameterizedTest(name = "sort={0} exact={1} fq={2}")
  @CsvSource({
    "'', true, '', true",
    "'score desc', true, '', true",
    "'score desc, num asc', true, '', true",
    "'num desc', true, '', false",
    "'num asc, score desc', true, '', false",
    "'', false, '', false",
    "'', true, '{!collapse field=category}', false"
  })
  void onlyRelevanceSortedExactRequestsAreCountedInsideTheMainSearch(
      String sort, boolean exact, String fq, boolean singlePass) throws Exception {
    List<Query> filters =
        SOLR.inRequest(
            params(
                "q",
                "content:alpha",
                "sort",
                sort,
                "fq",
                fq,
                ClauseStatsParams.ENABLE,
                "true",
                ClauseStatsParams.EXACT,
                String.valueOf(exact)),
            request -> {
              List<SearchComponent> components =
                  List.of(new QueryComponent(), new ClauseStatsComponent());
              ResponseBuilder rb =
                  new ResponseBuilder(request, new SolrQueryResponse(), components);
              for (SearchComponent component : components) {
                component.prepare(rb);
              }
              return Optional.ofNullable(rb.getFilters()).orElse(List.of());
            });

    assertThat(filters.contains(ScoreEveryMatch.INSTANCE)).isEqualTo(singlePass);
  }
}
