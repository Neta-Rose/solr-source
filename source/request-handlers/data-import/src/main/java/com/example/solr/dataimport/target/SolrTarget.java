package com.example.solr.dataimport.target;

import com.example.solr.dataimport.job.ImportProgress;
import com.example.solr.dataimport.job.ImportRequest.Mode;
import com.example.solr.dataimport.job.Retry;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.request.AbstractUpdateRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The cloud client routes each document to its shard leader. */
public final class SolrTarget implements DocumentTarget {

  private static final Logger log = LoggerFactory.getLogger(SolrTarget.class);
  private static final String MATCH_ALL = "*:*";

  private final SolrClient client;
  private final String collection;
  private final String uniqueKey;
  private final Mode mode;
  private final int retries;
  private final ImportProgress progress;

  public SolrTarget(
      SolrClient client,
      String collection,
      String uniqueKey,
      Mode mode,
      int retries,
      ImportProgress progress) {
    this.client = client;
    this.collection = collection;
    this.uniqueKey = uniqueKey;
    this.mode = mode;
    this.retries = retries;
    this.progress = progress;
  }

  @Override
  public void clean() {
    send(new UpdateRequest().deleteByQuery(MATCH_ALL));
    commit();
  }

  @Override
  public void write(List<SolrInputDocument> batch) throws InterruptedException {
    try {
      sendWithRetries(batch);
      progress.written(batch.size());
    } catch (SolrException rejected) {
      boolean isolateRejected =
          mode == Mode.STRICT && !Retry.isTransient(rejected) && batch.size() > 1;
      if (isolateRejected) {
        int middle = batch.size() / 2;
        write(batch.subList(0, middle));
        write(batch.subList(middle, batch.size()));
      } else {
        batch.forEach(document -> recordFailure(document, rejected.getMessage()));
      }
    }
  }

  @Override
  public void commit() {
    send(new UpdateRequest().setAction(UpdateRequest.ACTION.COMMIT, true, true));
  }

  @Override
  public void close() {}

  private void sendWithRetries(List<SolrInputDocument> batch) throws InterruptedException {
    for (int attempt = 0; ; attempt++) {
      try {
        send(new UpdateRequest().add(batch));
        return;
      } catch (SolrException e) {
        if (!Retry.isTransient(e) || attempt >= retries) {
          throw e;
        }
        progress.retried();
        Retry.pause(attempt);
      }
    }
  }

  private void send(AbstractUpdateRequest update) {
    try {
      client.request(update, collection);
    } catch (SolrServerException | IOException e) {
      throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, e.getMessage(), e);
    }
  }

  private void recordFailure(SolrInputDocument document, String reason) {
    String id = Objects.toString(document.getFieldValue(uniqueKey));
    progress.failed(id, reason);
    log.error("document not imported collection={} id={} reason={}", collection, id, reason);
  }
}
