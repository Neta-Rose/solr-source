package com.example.solr.clausestats;

/** Stable warning codes carried in the {@code warnings} list of the response. */
final class Warnings {

  static final String COUNTS_ARE_LOWER_BOUNDS = "counts_are_lower_bounds";
  static final String PARTIAL_RESULTS = "partial_results";
  static final String SCORES_NOT_COMPARABLE = "scores_not_comparable_across_shards";
  static final String NO_CLAUSES_INSTRUMENTED = "no_clauses_instrumented_possible_cache_hit";
  static final String NON_SCORING_CONTEXT_PREFIX = "tag_in_non_scoring_context:";
  static final String UNSUPPORTED_REQUEST_PREFIX = "unsupported_request:";

  private Warnings() {}

  static String nonScoringContext(String tag) {
    return NON_SCORING_CONTEXT_PREFIX + tag;
  }

  static String unsupportedRequest(String reason) {
    return UNSUPPORTED_REQUEST_PREFIX + reason;
  }

  static boolean explainsMissingTags(String warning) {
    return warning.startsWith(NON_SCORING_CONTEXT_PREFIX)
        || warning.startsWith(UNSUPPORTED_REQUEST_PREFIX);
  }
}
