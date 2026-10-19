package com.example.solr.clausestats;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;

/** The shard-to-coordinator wire format: raw sums only, never derived values. */
final class ShardStatsCodec {

  private ShardStatsCodec() {}

  static NamedList<Object> encode(ShardStats stats) {
    NamedList<Object> totals = new SimpleOrderedMap<>();
    totals.add("matchedDocs", stats.matchedDocs());
    totals.add("exact", stats.exact());

    NamedList<Object> tags = new SimpleOrderedMap<>();
    stats.tags().forEach((tag, totalsOfTag) -> tags.add(tag, encode(totalsOfTag)));

    NamedList<Object> out = new SimpleOrderedMap<>();
    out.add("totals", totals);
    out.add("tags", tags);
    out.add("warnings", List.copyOf(stats.warnings()));
    return out;
  }

  @SuppressWarnings("unchecked")
  static Optional<ShardStats> decode(Object payload) {
    if (!(payload instanceof NamedList<?> raw)) {
      return Optional.empty();
    }
    NamedList<Object> in = (NamedList<Object>) raw;
    NamedList<Object> totals = list(in.get("totals"));
    Map<String, TagTotals> tags = new TreeMap<>();
    list(in.get("tags"))
        .forEach(entry -> tags.put(entry.getKey(), decodeTag(list(entry.getValue()))));
    List<?> warnings = in.get("warnings") instanceof List<?> list ? list : List.of();
    return Optional.of(
        new ShardStats(
            longOf(totals.get("matchedDocs")),
            !Boolean.FALSE.equals(totals.get("exact")),
            new TreeMap<>(tags),
            new TreeSet<>(warnings.stream().map(String::valueOf).toList())));
  }

  private static NamedList<Object> encode(TagTotals totals) {
    NamedList<Object> tag = new SimpleOrderedMap<>();
    tag.add("collected", totals.collected().wireName());
    tag.add("docCount", totals.docCount());
    if (totals.collected() == CollectMode.SCORE) {
      tag.add("scoreSum", totals.scoreSum());
      tag.add("scoreSumSq", totals.scoreSumSq());
      tag.add("scoreMax", totals.scoreMax());
    }
    return tag;
  }

  private static TagTotals decodeTag(NamedList<Object> tag) {
    return new TagTotals(
        CollectMode.SCORE.wireName().equals(tag.get("collected"))
            ? CollectMode.SCORE
            : CollectMode.COUNT,
        longOf(tag.get("docCount")),
        doubleOf(tag.get("scoreSum")),
        doubleOf(tag.get("scoreSumSq")),
        (float) doubleOf(tag.get("scoreMax")));
  }

  @SuppressWarnings("unchecked")
  private static NamedList<Object> list(Object value) {
    return value instanceof NamedList<?> list ? (NamedList<Object>) list : new SimpleOrderedMap<>();
  }

  private static long longOf(Object value) {
    return value instanceof Number number ? number.longValue() : 0L;
  }

  private static double doubleOf(Object value) {
    return value instanceof Number number ? number.doubleValue() : 0.0;
  }
}
