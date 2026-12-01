package com.example.solr.dataimport.job;

import com.example.solr.dataimport.job.ImportProgress.State;
import com.example.solr.dataimport.job.ImportRequest.ImportSettings;
import com.example.solr.dataimport.job.ImportRequest.Mode;
import com.example.solr.dataimport.source.DocumentSource;
import com.example.solr.dataimport.target.DocumentTarget;
import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.util.ExecutorUtil;
import org.apache.solr.common.util.SolrNamedThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Readers (one per source partition) fill a bounded queue that writers drain into the target; the
 * bound keeps memory at about {@code 2 x writers} batches.
 */
public final class ImportJob implements Runnable {

  private static final Logger log = LoggerFactory.getLogger(ImportJob.class);
  private static final List<SolrInputDocument> END_OF_INPUT = List.of();
  private static final String READER_THREAD = "data-import-reader";
  private static final String WRITER_THREAD = "data-import-writer";

  private final ImportSettings settings;
  private final DocumentSource source;
  private final DocumentTarget target;
  private final ImportProgress progress;
  private final AtomicLong unclaimedMaxDocs;
  private final AtomicReference<Throwable> fatal = new AtomicReference<>();
  private final BlockingQueue<List<SolrInputDocument>> batches;
  private volatile boolean aborted;

  public ImportJob(
      ImportSettings settings,
      DocumentSource source,
      DocumentTarget target,
      ImportProgress progress) {
    this.settings = settings;
    this.source = source;
    this.target = target;
    this.progress = progress;
    this.unclaimedMaxDocs = new AtomicLong(settings.maxDocs());
    this.batches = new ArrayBlockingQueue<>(settings.writers() * 2);
  }

  public ImportProgress progress() {
    return progress;
  }

  public void abort() {
    aborted = true;
  }

  @Override
  public void run() {
    ExecutorService readers = pool(READER_THREAD, settings.readers());
    ExecutorService writers = pool(WRITER_THREAD, settings.writers());
    try {
      if (settings.clean()) {
        target.clean();
      }
      List<DocumentSource.Partition> partitions = source.partitions();
      List<Future<?>> writing =
          IntStream.range(0, settings.writers())
              .<Future<?>>mapToObj(writer -> writers.submit(this::drain))
              .toList();
      List<Future<?>> reading =
          partitions.stream()
              .<Future<?>>map(partition -> readers.submit(() -> read(partition)))
              .toList();
      countExpected();
      awaitAll(reading);
      for (int i = 0; i < settings.writers(); i++) {
        batches.put(END_OF_INPUT);
      }
      awaitAll(writing);
      if (fatal.get() != null) {
        throw fatal.get();
      }
      if (aborted) {
        progress.finish(State.ABORTED, "");
        return;
      }
      if (settings.commit()) {
        target.commit();
      }
      boolean strictFailures = progress.failedCount() > 0 && settings.mode() == Mode.STRICT;
      progress.finish(strictFailures ? State.COMPLETED_WITH_FAILURES : State.COMPLETED, "");
    } catch (Throwable e) {
      log.error("data import failed", e);
      progress.finish(State.FAILED, String.valueOf(e.getMessage()));
    } finally {
      readers.shutdownNow();
      writers.shutdownNow();
      closeQuietly();
    }
  }

  private void countExpected() throws InterruptedException {
    try {
      progress.expected(Math.min(settings.maxDocs(), source.expected()));
    } catch (SolrException e) {
      log.warn("could not count the source; progress has no total", e);
    }
  }

  private Void read(DocumentSource.Partition partition) throws InterruptedException {
    try {
      partition.read(this::enqueue);
    } catch (RuntimeException e) {
      fatal.compareAndSet(null, e);
      aborted = true;
    }
    return null;
  }

  private boolean enqueue(List<SolrInputDocument> page) throws InterruptedException {
    if (aborted) {
      return false;
    }
    int taken = claimFromMaxDocs(page.size());
    if (taken == 0) {
      return false;
    }
    progress.fetched(taken);
    List<SolrInputDocument> claimed = page.subList(0, taken);
    for (int from = 0; from < claimed.size(); from += settings.batchSize()) {
      List<SolrInputDocument> batch =
          claimed.subList(from, Math.min(claimed.size(), from + settings.batchSize()));
      while (!batches.offer(batch, 1, TimeUnit.SECONDS)) {
        if (aborted) {
          return false;
        }
      }
    }
    return taken == page.size();
  }

  private int claimFromMaxDocs(int wanted) {
    while (true) {
      long left = unclaimedMaxDocs.get();
      int taken = (int) Math.min(left, wanted);
      if (taken == 0 || unclaimedMaxDocs.compareAndSet(left, left - taken)) {
        return taken;
      }
    }
  }

  private Void drain() throws InterruptedException {
    while (true) {
      List<SolrInputDocument> batch = batches.take();
      if (isEndOfInput(batch)) {
        return null;
      }
      if (!aborted) {
        try {
          target.write(batch);
        } catch (RuntimeException e) {
          fatal.compareAndSet(null, e);
          aborted = true;
        }
      }
    }
  }

  private static boolean isEndOfInput(List<SolrInputDocument> batch) {
    return batch.isEmpty();
  }

  private static void awaitAll(List<Future<?>> futures) throws Exception {
    for (Future<?> future : futures) {
      future.get();
    }
  }

  private void closeQuietly() {
    for (Closeable closeable : List.<Closeable>of(source, target)) {
      try {
        closeable.close();
      } catch (IOException e) {
        log.warn("could not close {}", closeable, e);
      }
    }
  }

  private static ExecutorService pool(String name, int threads) {
    return ExecutorUtil.newMDCAwareFixedThreadPool(threads, new SolrNamedThreadFactory(name));
  }
}
