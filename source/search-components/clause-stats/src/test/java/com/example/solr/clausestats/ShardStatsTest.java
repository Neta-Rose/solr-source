package com.example.solr.clausestats;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.TreeMap;
import java.util.TreeSet;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class ShardStatsTest {

  @Provide
  static Arbitrary<ShardStats> shards() {
    Arbitrary<TagTotals> scored =
        Combinators.combine(
                Arbitraries.longs().between(0, 10_000),
                Arbitraries.integers().between(0, 10_000),
                Arbitraries.integers().between(0, 10_000),
                Arbitraries.integers().between(0, 100))
            .as((docs, sum, sumSq, max) -> new TagTotals(CollectMode.SCORE, docs, sum, sumSq, max));
    Arbitrary<TagTotals> counted =
        Arbitraries.longs()
            .between(0, 10_000)
            .map(docs -> new TagTotals(CollectMode.COUNT, docs, 0, 0, 0f));
    Arbitrary<String> tags =
        Arbitraries.of("recency", "content", "content.phrase", "content.terms");
    Arbitrary<String> warnings =
        Arbitraries.of("counts_are_lower_bounds", "tag_in_non_scoring_context:x");

    return Combinators.combine(
            Arbitraries.longs().between(0, 100_000),
            Arbitraries.of(true, false),
            Arbitraries.maps(tags, Arbitraries.oneOf(scored, counted)).ofMaxSize(4),
            warnings.set().ofMaxSize(2))
        .as(
            (matched, exact, tagMap, warningSet) ->
                new ShardStats(matched, exact, new TreeMap<>(tagMap), new TreeSet<>(warningSet)));
  }

  @Property
  void mergeIsAssociative(
      @ForAll("shards") ShardStats a,
      @ForAll("shards") ShardStats b,
      @ForAll("shards") ShardStats c) {
    assertThat(a.merge(b).merge(c)).isEqualTo(a.merge(b.merge(c)));
  }

  @Property
  void mergeIsCommutative(@ForAll("shards") ShardStats a, @ForAll("shards") ShardStats b) {
    assertThat(a.merge(b)).isEqualTo(b.merge(a));
  }

  @Property
  void emptyIsTheIdentity(@ForAll("shards") ShardStats a) {
    assertThat(ShardStats.EMPTY.merge(a)).isEqualTo(a);
    assertThat(a.merge(ShardStats.EMPTY)).isEqualTo(a);
  }

  @Property
  void codecRoundTrips(@ForAll("shards") ShardStats stats) {
    assertThat(ShardStatsCodec.decode(ShardStatsCodec.encode(stats))).contains(stats);
  }

  @Property
  void countsAreAdditiveAcrossShards(
      @ForAll("shards") ShardStats a, @ForAll("shards") ShardStats b) {
    ShardStats merged = a.merge(b);
    assertThat(merged.matchedDocs()).isEqualTo(a.matchedDocs() + b.matchedDocs());
    merged
        .tags()
        .forEach(
            (tag, totals) -> assertThat(totals.docCount()).isEqualTo(docs(a, tag) + docs(b, tag)));
  }

  private static long docs(ShardStats stats, String tag) {
    TagTotals totals = stats.tags().get(tag);
    return totals == null ? 0 : totals.docCount();
  }
}
