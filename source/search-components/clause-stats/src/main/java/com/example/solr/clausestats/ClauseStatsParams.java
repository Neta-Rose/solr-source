package com.example.solr.clausestats;

import java.util.List;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;

/** The {@code clauseStats.*} request parameters. */
public record ClauseStatsParams(
    CollectMode collect, TagSelector tags, float sample, boolean exact, boolean rollup) {

  public static final String ENABLE = "clauseStats";
  public static final String COLLECT = "clauseStats.collect";
  public static final String TAGS = "clauseStats.tags";
  public static final String SAMPLE = "clauseStats.sample";
  public static final String EXACT = "clauseStats.exact";
  public static final String ROLLUP = "clauseStats.rollup";

  private static final List<String> FORWARDED = List.of(COLLECT, TAGS, SAMPLE, EXACT, ROLLUP);

  public ClauseStatsParams {
    if (!(sample > 0f && sample <= 1f) || Sampling.thresholdFor(sample) == 0) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST,
          SAMPLE + " must be in (0, 1] and at least 0.0001, got: " + sample);
    }
  }

  public static boolean enabled(SolrParams params) {
    return params.getBool(ENABLE, false);
  }

  public static ClauseStatsParams parse(SolrParams params) {
    return new ClauseStatsParams(
        CollectMode.parse(params.get(COLLECT, CollectMode.SCORE.wireName())),
        TagSelector.parse(params.get(TAGS)),
        params.getFloat(SAMPLE, 1f),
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

  public int sampleThreshold() {
    return Sampling.thresholdFor(sample);
  }

  public boolean sampling() {
    return sampleThreshold() < Sampling.SCALE;
  }

  public double extrapolationFactor() {
    return (double) Sampling.SCALE / sampleThreshold();
  }
}
