package com.example.solr.clausestats;

import java.util.Collections;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;

/** One shard's raw clause statistics; merging is associative, so any number of shards fold. */
record ShardStats(
    long matchedDocs,
    boolean exact,
    NavigableMap<String, TagTotals> tags,
    NavigableSet<String> warnings) {

  static final ShardStats EMPTY =
      new ShardStats(0, true, Collections.emptyNavigableMap(), Collections.emptyNavigableSet());

  ShardStats {
    tags = Collections.unmodifiableNavigableMap(new TreeMap<>(tags));
    warnings = Collections.unmodifiableNavigableSet(new TreeSet<>(warnings));
  }

  ShardStats merge(ShardStats other) {
    NavigableMap<String, TagTotals> mergedTags = new TreeMap<>(tags);
    other.tags.forEach((tag, totals) -> mergedTags.merge(tag, totals, TagTotals::plus));
    NavigableSet<String> mergedWarnings = new TreeSet<>(warnings);
    mergedWarnings.addAll(other.warnings);
    return new ShardStats(
        matchedDocs + other.matchedDocs, exact && other.exact, mergedTags, mergedWarnings);
  }
}
