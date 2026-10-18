package com.example.solr.clausestats;

import static com.example.solr.testing.Responses.section;

import java.util.List;
import java.util.stream.IntStream;
import org.apache.solr.common.util.NamedList;

/** Typed read access to the {@code clauseStats} section of a response. */
record ClauseStatsResponse(NamedList<Object> stats) {

  static ClauseStatsResponse of(NamedList<Object> response) {
    return new ClauseStatsResponse(section(response, "clauseStats"));
  }

  List<String> tags() {
    NamedList<Object> tags = section(stats, "tags");
    return IntStream.range(0, tags.size()).mapToObj(tags::getName).toList();
  }

  Object tag(String tag, String field) {
    return section(stats, "tags", tag).get(field);
  }

  long docCount(String tag) {
    return ((Number) tag(tag, "docCount")).longValue();
  }

  double number(String tag, String field) {
    return ((Number) tag(tag, field)).doubleValue();
  }

  Object total(String field) {
    return section(stats, "totals").get(field);
  }

  NamedList<Object> rollup(String group) {
    return section(stats, "rollup", group);
  }

  @SuppressWarnings("unchecked")
  List<String> warnings() {
    return (List<String>) stats.get("warnings");
  }
}
