package com.example.solr.clausestats;

import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.stream.IntStream;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;

/**
 * Derives the {@code clauseStats} response section from merged raw sums: shares, means, standard
 * deviations, sample extrapolation, the dotted rollup and warnings. The only place anything is
 * derived, so single-node and distributed responses are produced by the same code.
 */
final class ClauseStatsReport {

  private final ClauseStatsParams params;
  private final ShardStats stats;
  private final int shards;
  private final boolean scoresComparable;

  private ClauseStatsReport(
      ClauseStatsParams params, ShardStats stats, int shards, boolean globalStats) {
    this.params = params;
    this.stats = stats;
    this.shards = shards;
    this.scoresComparable = shards <= 1 || globalStats;
  }

  static NamedList<Object> render(
      ClauseStatsParams params, ShardStats stats, int shards, boolean globalStats) {
    return new ClauseStatsReport(params, stats, shards, globalStats).render();
  }

  private NamedList<Object> render() {
    NamedList<Object> out = new SimpleOrderedMap<>();
    out.add("totals", totals());
    out.add("tags", tags());
    if (params.rollup()) {
      out.add("rollup", rollup());
    }
    out.add("warnings", List.copyOf(warnings()));
    return out;
  }

  private NamedList<Object> totals() {
    NamedList<Object> totals = new SimpleOrderedMap<>();
    totals.add("matchedDocs", stats.matchedDocs());
    if (scoresComparable) {
      totals.add("scoreSum", extrapolated(totalScore()));
    }
    totals.add("shards", shards);
    totals.add("exact", stats.exact());
    totals.add("sampleRate", params.sample());
    totals.add("sampled", params.sampling());
    return totals;
  }

  private NamedList<Object> tags() {
    NamedList<Object> tags = new SimpleOrderedMap<>();
    stats.tags().forEach((tag, totals) -> tags.add(tag, tag(totals)));
    return tags;
  }

  private NamedList<Object> tag(TagTotals totals) {
    NamedList<Object> tag = new SimpleOrderedMap<>();
    tag.add("collected", totals.collected().wireName());
    tag.add("basis", "score");
    tag.add("docCount", extrapolatedCount(totals.docCount()));
    tag.add("docShare", ratio((double) totals.docCount() * factor(), (double) stats.matchedDocs()));
    if (totals.collected() == CollectMode.SCORE && scoresComparable) {
      tag.add("scoreSum", extrapolated(totals.scoreSum()));
      tag.add("scoreShare", ratio(totals.scoreSum(), totalScore()));
      tag.add("scoreMax", totals.scoreMax());
      tag.add("scoreMean", round(mean(totals)));
      tag.add("scoreStddev", round(stddev(totals)));
    }
    return tag;
  }

  private NamedList<Object> rollup() {
    NamedList<Object> rollup = new SimpleOrderedMap<>();
    groups().forEach(group -> rollup.add(group, group(group)));
    return rollup;
  }

  private NamedList<Object> group(String group) {
    List<TagTotals> members =
        stats.tags().entrySet().stream()
            .filter(e -> e.getKey().equals(group) || e.getKey().startsWith(group + "."))
            .map(Map.Entry::getValue)
            .toList();
    List<TagTotals> scored = members.stream().filter(ClauseStatsReport::scored).toList();

    NamedList<Object> out = new SimpleOrderedMap<>();
    out.add(
        "docCountSum", extrapolatedCount(members.stream().mapToLong(TagTotals::docCount).sum()));
    if (!scored.isEmpty() && scoresComparable) {
      out.add("scoreSum", extrapolated(scored.stream().mapToDouble(TagTotals::scoreSum).sum()));
    }
    return out;
  }

  private NavigableSet<String> groups() {
    NavigableSet<String> groups = new TreeSet<>();
    stats
        .tags()
        .keySet()
        .forEach(
            tag ->
                IntStream.range(0, tag.length())
                    .filter(i -> tag.charAt(i) == '.')
                    .mapToObj(i -> tag.substring(0, i))
                    .forEach(groups::add));
    return groups;
  }

  private NavigableSet<String> warnings() {
    NavigableSet<String> warnings = new TreeSet<>(stats.warnings());
    if (!scoresComparable) {
      warnings.add(Warnings.SCORES_NOT_COMPARABLE);
    }
    if (!stats.exact()) {
      warnings.add(Warnings.COUNTS_ARE_LOWER_BOUNDS);
    }
    boolean emptinessExplained =
        stats.warnings().stream().anyMatch(w -> w.startsWith(Warnings.NON_SCORING_CONTEXT_PREFIX));
    if (stats.tags().isEmpty() && stats.matchedDocs() > 0 && !emptinessExplained) {
      warnings.add(Warnings.NO_CLAUSES_INSTRUMENTED);
    }
    return warnings;
  }

  private double totalScore() {
    return stats.tags().values().stream()
        .filter(ClauseStatsReport::scored)
        .mapToDouble(TagTotals::scoreSum)
        .sum();
  }

  private static boolean scored(TagTotals totals) {
    return totals.collected() == CollectMode.SCORE;
  }

  private double factor() {
    return params.sampling() ? params.extrapolationFactor() : 1.0;
  }

  private long extrapolatedCount(long count) {
    return params.sampling() ? Math.round(count * factor()) : count;
  }

  private double extrapolated(double sum) {
    return round(sum * factor());
  }

  private static double mean(TagTotals totals) {
    return totals.docCount() == 0 ? 0 : totals.scoreSum() / totals.docCount();
  }

  private static double stddev(TagTotals totals) {
    if (totals.docCount() == 0) {
      return 0;
    }
    double mean = mean(totals);
    double variance = totals.scoreSumSq() / totals.docCount() - mean * mean;
    return variance <= 0 ? 0 : Math.sqrt(variance);
  }

  private static double ratio(double part, double whole) {
    return whole <= 0 ? 0.0 : round(part / whole);
  }

  private static double round(double value) {
    return Double.isFinite(value) ? Math.round(value * 1_000_000d) / 1_000_000d : 0.0;
  }
}
