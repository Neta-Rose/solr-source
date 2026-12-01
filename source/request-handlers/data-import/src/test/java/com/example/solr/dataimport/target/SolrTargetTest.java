package com.example.solr.dataimport.target;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.dataimport.job.ImportProgress;
import com.example.solr.dataimport.job.ImportRequest.Mode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.Test;

class SolrTargetTest {

  private final ImportProgress progress = new ImportProgress();

  @Test
  void strictModeIsolatesExactlyTheRejectedDocuments() throws Exception {
    FakeSolr solr = new FakeSolr(Set.of("doc-13", "doc-77"), 0);

    target(solr, Mode.STRICT, 0).write(documents(100));

    assertThat(solr.indexed).hasSize(98).doesNotContain("doc-13", "doc-77");
    assertThat(progress.failures())
        .extracting(ImportProgress.Failure::id)
        .containsExactlyInAnyOrder("doc-13", "doc-77");
    assertThat(progress.progress()).containsEntry("written", 98L);
  }

  @Test
  void lenientModeRecordsTheWholeRejectedBatch() throws Exception {
    FakeSolr solr = new FakeSolr(Set.of("doc-3"), 0);

    target(solr, Mode.LENIENT, 0).write(documents(10));

    assertThat(solr.indexed).isEmpty();
    assertThat(progress.failedCount()).isEqualTo(10);
  }

  @Test
  void transientFailuresAreRetriedBeforeAnythingIsRecorded() throws Exception {
    FakeSolr solr = new FakeSolr(Set.of(), 2);

    target(solr, Mode.STRICT, 3).write(documents(5));

    assertThat(solr.indexed).hasSize(5);
    assertThat(progress.failedCount()).isZero();
    assertThat(progress.progress()).containsEntry("retries", 2L);
  }

  @Test
  void aServerThatStaysDownFailsTheBatchOnceRetriesRunOut() throws Exception {
    FakeSolr solr = new FakeSolr(Set.of(), Integer.MAX_VALUE);

    target(solr, Mode.STRICT, 1).write(documents(4));

    assertThat(progress.failedCount()).isEqualTo(4);
    assertThat(solr.calls).isEqualTo(2);
  }

  private SolrTarget target(SolrClient client, Mode mode, int retries) {
    return new SolrTarget(client, "target", "id", mode, retries, progress);
  }

  private static List<SolrInputDocument> documents(int count) {
    return IntStream.range(0, count)
        .mapToObj(
            i -> {
              SolrInputDocument document = new SolrInputDocument();
              document.setField("id", "doc-" + i);
              return document;
            })
        .toList();
  }

  /** Rejects any batch holding a rejected id; answers 503 to the first {@code outages} calls. */
  private static final class FakeSolr extends SolrClient {
    private static final long serialVersionUID = 1L;
    private final Set<String> rejected;
    private int outages;
    final List<String> indexed = new ArrayList<>();
    int calls;

    FakeSolr(Set<String> rejected, int outages) {
      this.rejected = rejected;
      this.outages = outages;
    }

    @Override
    public NamedList<Object> request(SolrRequest<?> request, String collection) {
      calls++;
      if (outages > 0) {
        outages--;
        throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, "node restarting");
      }
      List<String> ids =
          ((UpdateRequest) request)
              .getDocuments().stream().map(d -> (String) d.getFieldValue("id")).toList();
      if (ids.stream().anyMatch(rejected::contains)) {
        throw new SolrException(ErrorCode.BAD_REQUEST, "ERROR: [doc] Error adding field");
      }
      indexed.addAll(ids);
      return new NamedList<>();
    }

    @Override
    public void close() {}
  }
}
