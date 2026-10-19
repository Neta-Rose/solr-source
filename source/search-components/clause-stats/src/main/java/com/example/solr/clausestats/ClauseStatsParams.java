package com.example.solr.clausestats;

import java.util.List;
import java.util.Optional;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;

/** The {@code clauseStats.*} request parameters. */
public record ClauseStatsParams(
    CollectMode collect, TagSelector tags, boolean exact, boolean rollup) {

  public static final String ENABLE = "clauseStats";
  public static final String COLLECT = "clauseStats.collect";
  public static final String TAGS = "clauseStats.tags";
  public static final String EXACT = "clauseStats.exact";
  public static final String ROLLUP = "clauseStats.rollup";

  private static final List<String> FORWARDED = List.of(COLLECT, TAGS, EXACT, ROLLUP);

  public static boolean enabled(SolrParams params) {
    return params.getBool(ENABLE, false);
  }

  public static ClauseStatsParams parse(SolrParams params) {
    return new ClauseStatsParams(
        CollectMode.parse(params.get(COLLECT, CollectMode.SCORE.wireName())),
        TagSelector.parse(params.get(TAGS)),
        params.getBool(EXACT, true),
        params.getBool(ROLLUP, true));
  }

  public static void forward(SolrParams from, ModifiableSolrParams to) {
    to.set(ENABLE, true);
    FORWARDED.forEach(name -> Optional.ofNullable(from.get(name)).ifPresent(v -> to.set(name, v)));
  }

  public CollectMode collectFor(Optional<CollectMode> override) {
    return override.orElse(collect);
  }
}
