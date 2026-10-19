package com.example.solr.clausestats;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import org.apache.lucene.search.CollectorManager;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.Scorable;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.SimpleCollector;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.search.QueryUtils;
import org.apache.solr.search.SolrIndexSearcher;

/**
 * Scores every match of the request's query and filters once, without sorting or collecting
 * documents. Used when the main search did not score every match itself: a field sort, or a result
 * served from the query result cache.
 */
final class StatsPass {

  private StatsPass() {}

  static long run(ResponseBuilder rb) throws IOException {
    SolrIndexSearcher searcher = rb.req.getSearcher();
    List<Query> filters = rb.getFilters();
    Query filter =
        filters == null || filters.isEmpty() ? null : searcher.getDocSet(filters).makeQuery();
    Query query = QueryUtils.combineQueryAndFilter(QueryUtils.makeQueryable(rb.getQuery()), filter);
    return searcher.search(query, new ScoringCounters());
  }

  private static final class ScoringCounters implements CollectorManager<ScoringCounter, Long> {

    @Override
    public ScoringCounter newCollector() {
      return new ScoringCounter();
    }

    @Override
    public Long reduce(Collection<ScoringCounter> counters) {
      return counters.stream().mapToLong(counter -> counter.matches).sum();
    }
  }

  private static final class ScoringCounter extends SimpleCollector {
    private Scorable scorer;
    private long matches;

    @Override
    public ScoreMode scoreMode() {
      return ScoreMode.COMPLETE;
    }

    @Override
    public void setScorer(Scorable scorer) {
      this.scorer = scorer;
    }

    @Override
    public void collect(int doc) throws IOException {
      scorer.score();
      matches++;
    }
  }
}
