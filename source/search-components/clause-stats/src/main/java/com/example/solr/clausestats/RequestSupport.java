package com.example.solr.clausestats;

import java.util.List;
import java.util.Optional;
import org.apache.lucene.search.Query;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.search.PostFilter;

/**
 * Decides whether a request's first scoring pass scores every matching document. Only then are the
 * counts exact; otherwise the request is declined with a reason instead of reporting partial
 * counts.
 */
final class RequestSupport {

  static final String POST_FILTER = "post_filter";

  private static final int POST_FILTER_MIN_COST = 100;

  private RequestSupport() {}

  static Optional<String> unsupportedReason(ResponseBuilder rb) {
    if (hasPostFilter(rb.getFilters())) {
      return Optional.of(POST_FILTER);
    }
    return Optional.empty();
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
