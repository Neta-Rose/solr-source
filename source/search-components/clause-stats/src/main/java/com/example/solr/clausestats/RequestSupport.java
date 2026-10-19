package com.example.solr.clausestats;

import java.util.List;
import java.util.Optional;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.SortField;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.search.PostFilter;
import org.apache.solr.search.SortSpec;

/**
 * Decides whether a request's first scoring pass scores every matching document. Only then are the
 * counts exact; otherwise the request is declined with a reason instead of reporting partial
 * counts.
 */
final class RequestSupport {

  static final String SORT = "sort";
  static final String POST_FILTER = "post_filter";

  private static final int POST_FILTER_MIN_COST = 100;

  private RequestSupport() {}

  static Optional<String> unsupportedReason(ResponseBuilder rb) {
    if (!scoresFirst(rb.getSortSpec())) {
      return Optional.of(SORT);
    }
    if (hasPostFilter(rb.getFilters())) {
      return Optional.of(POST_FILTER);
    }
    return Optional.empty();
  }

  static boolean scoresFirst(SortSpec spec) {
    return spec == null
        || spec.getSort() == null
        || spec.getSort().getSort()[0].getType() == SortField.Type.SCORE;
  }

  static boolean hasPostFilter(List<Query> filters) {
    return filters != null
        && filters.stream()
            .anyMatch(
                filter ->
                    filter instanceof PostFilter post
                        && !post.getCache()
                        && post.getCost() >= POST_FILTER_MIN_COST);
  }
}
