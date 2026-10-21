package com.example.solr.reindex;

import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.solr.common.SolrInputDocument;

final class DualWriter implements Runnable {

  private final Cluster first;
  private final String firstCollection;
  private final Cluster second;
  private final String secondCollection;
  private final int idSpace;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final AtomicInteger operations = new AtomicInteger();
  private final SplittableRandom random = new SplittableRandom(42);

  DualWriter(
      Cluster first, String firstCollection, Cluster second, String secondCollection, int idSpace) {
    this.first = first;
    this.firstCollection = firstCollection;
    this.second = second;
    this.secondCollection = secondCollection;
    this.idSpace = idSpace;
  }

  @Override
  public void run() {
    int round = 0;
    while (running.get()) {
      round++;
      try {
        apply(round);
        operations.incrementAndGet();
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }

  void stop() {
    running.set(false);
  }

  int operations() {
    return operations.get();
  }

  private void apply(int round) throws Exception {
    int n = random.nextInt(idSpace + 500);
    switch (random.nextInt(10)) {
      case 0 -> {
        String query = "num:[" + n + " TO " + (n + 3) + "]";
        first.client().deleteByQuery(firstCollection, query);
        second.client().deleteByQuery(secondCollection, query);
      }
      case 1, 2 -> {
        first.client().deleteById(firstCollection, Corpus.id(n));
        second.client().deleteById(secondCollection, Corpus.id(n));
      }
      default -> {
        SolrInputDocument doc = Corpus.document(n);
        doc.setField("title", "revision " + round);
        first.client().add(firstCollection, List.of(doc));
        second.client().add(secondCollection, List.of(doc.deepCopy()));
      }
    }
  }
}
