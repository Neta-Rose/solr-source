package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.testing.EmbeddedSolrExtension;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeMap;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class CopyLedgerIT {

  @RegisterExtension
  static final EmbeddedSolrExtension solr = EmbeddedSolrExtension.withConfigSet("reindex/conf");

  @Test
  void returnsEveryRecordInIdOrderAcrossConcurrentWriters() throws Exception {
    TreeMap<String, Long> expected = new TreeMap<>(SortedIds.ORDER);
    SplittableRandom random = new SplittableRandom(7);
    for (int i = 0; i < 200_000; i++) {
      String id = randomId(random);
      expected.put(id, random.nextBoolean() ? CopyLedger.SEEN : random.nextLong(1, Long.MAX_VALUE));
    }
    List<IdVersion> read =
        solr.inRequest(
            new ModifiableSolrParams(),
            request -> {
              try (CopyLedger ledger = CopyLedger.create(request.getCore(), "ledger-job")) {
                List<String> ids = new ArrayList<>(expected.keySet());
                ids.parallelStream().forEach(id -> ledger.record(id, expected.get(id)));
                ledger.seal();
              }
              List<IdVersion> records = new ArrayList<>();
              try (CopyLedger.Reader reader = CopyLedger.open(request.getCore(), "ledger-job")) {
                reader.forEachRemaining(records::add);
              }
              CopyLedger.discard(request.getCore(), "ledger-job");
              return records;
            });

    assertThat(read).extracting(IdVersion::id).containsExactlyElementsOf(expected.keySet());
    assertThat(read).allSatisfy(r -> assertThat(r.version()).isEqualTo(expected.get(r.id())));
  }

  @Test
  void refusesToConvergeWithoutTheLedgerOfTheCopy() {
    assertThatThrownBy(
            () ->
                solr.inRequest(
                    new ModifiableSolrParams(),
                    request -> CopyLedger.open(request.getCore(), "never-copied")))
        .isInstanceOfSatisfying(
            SolrException.class, e -> assertThat(e.getMessage()).contains("restarted"));
  }

  private static String randomId(SplittableRandom random) {
    StringBuilder id = new StringBuilder();
    int length = random.nextInt(1, 24);
    for (int i = 0; i < length; i++) {
      id.appendCodePoint(
          switch (random.nextInt(4)) {
            case 0 -> random.nextInt('a', 'z' + 1);
            case 1 -> random.nextInt('0', '9' + 1);
            case 2 -> random.nextInt(0xC0, 0x24F);
            default -> random.nextInt(0x1F300, 0x1F5FF);
          });
    }
    return id.toString();
  }
}
