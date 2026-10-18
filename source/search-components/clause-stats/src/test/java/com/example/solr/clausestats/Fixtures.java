package com.example.solr.clausestats;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.solr.common.util.NamedList;

final class Fixtures {

  private Fixtures() {}

  record Tag(String name, TagTotals totals) {}

  static Tag score(String name, long docs, double sum, double sumSq, float max) {
    return new Tag(name, new TagTotals(CollectMode.SCORE, docs, sum, sumSq, max));
  }

  static Tag count(String name, long docs) {
    return new Tag(name, new TagTotals(CollectMode.COUNT, docs, 0, 0, 0f));
  }

  static ShardStats shard(long matchedDocs, Tag... tags) {
    return shard(matchedDocs, true, List.of(), tags);
  }

  static ShardStats shard(long matchedDocs, boolean exact, List<String> warnings, Tag... tags) {
    Map<String, TagTotals> byName =
        Arrays.stream(tags).collect(Collectors.toMap(Tag::name, Tag::totals, TagTotals::plus));
    return new ShardStats(matchedDocs, exact, new TreeMap<>(byName), new TreeSet<>(warnings));
  }

  static Object get(NamedList<?> list, String... path) {
    Object node = list;
    for (String name : path) {
      node = ((NamedList<?>) node).get(name);
    }
    return node;
  }

  static List<String> keys(Object list) {
    NamedList<?> named = (NamedList<?>) list;
    return java.util.stream.IntStream.range(0, named.size()).mapToObj(named::getName).toList();
  }

  @SuppressWarnings("unchecked")
  static List<String> warnings(NamedList<?> report) {
    return (List<String>) report.get("warnings");
  }
}
