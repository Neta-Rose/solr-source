package com.example.solr.clausestats;

import static com.example.solr.clausestats.Fixtures.count;
import static com.example.solr.clausestats.Fixtures.get;
import static com.example.solr.clausestats.Fixtures.score;
import static com.example.solr.clausestats.Fixtures.shard;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.Test;

class ShardStatsCodecTest {

  @Test
  void encodesRawSumsAndNoDerivedValues() {
    NamedList<Object> wire =
        ShardStatsCodec.encode(shard(100, score("a", 10, 20.0, 50.0, 3f), count("b", 7)));

    assertThat(get(wire, "totals", "matchedDocs")).isEqualTo(100L);
    assertThat(get(wire, "tags", "a", "scoreSumSq")).isEqualTo(50.0);
    assertThat(get(wire, "tags", "a", "docShare")).isNull();
    assertThat(get(wire, "tags", "b", "scoreSum")).isNull();
  }

  @Test
  void ignoresPayloadsThatAreNotStatistics() {
    assertThat(ShardStatsCodec.decode(null)).isEmpty();
    assertThat(ShardStatsCodec.decode("garbage")).isEmpty();
  }

  @Test
  void aTagWithAnUnreadableModeIsTreatedAsCountOnly() {
    NamedList<Object> wire = ShardStatsCodec.encode(shard(10, score("a", 3, 1, 1, 1f)));
    ((NamedList<?>) get(wire, "tags", "a")).setVal(0, null);

    assertThat(ShardStatsCodec.decode(wire).orElseThrow().tags().get("a").collected())
        .isEqualTo(CollectMode.COUNT);
  }
}
