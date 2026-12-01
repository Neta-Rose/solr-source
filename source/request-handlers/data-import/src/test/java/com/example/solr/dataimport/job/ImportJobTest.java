package com.example.solr.dataimport.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.dataimport.job.ImportProgress.State;
import com.example.solr.dataimport.job.ImportRequest.ImportSettings;
import com.example.solr.dataimport.job.ImportRequest.Mode;
import com.example.solr.dataimport.source.DocumentSource;
import com.example.solr.dataimport.target.DocumentTarget;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.apache.solr.common.SolrInputDocument;
import org.junit.jupiter.api.Test;

class ImportJobTest {

  @Property(tries = 50)
  void writesEveryDocumentOnceOrExactlyMaxDocs(
      @ForAll @IntRange(min = 1, max = 6) int partitions,
      @ForAll @IntRange(min = 0, max = 400) int perPartition,
      @ForAll @IntRange(min = 1, max = 64) int pageSize,
      @ForAll @IntRange(min = 1, max = 3000) int maxDocs,
      @ForAll boolean limited) {
    long limit = limited ? maxDocs : Long.MAX_VALUE;
    RecordingTarget target = new RecordingTarget();
    ImportJob job =
        new ImportJob(
            settings(limit, pageSize),
            new PagedSource(partitions, perPartition, pageSize),
            target,
            new ImportProgress());

    job.run();

    long expected = Math.min(limit, (long) partitions * perPartition);
    assertThat(job.progress().state()).isEqualTo(State.COMPLETED);
    assertThat(target.ids).hasSize((int) expected).doesNotHaveDuplicates();
    assertThat(job.progress().progress()).containsEntry("fetched", expected);
  }

  @Test
  void failedDocumentsInStrictModeEndTheImportAsCompletedWithFailures() {
    ImportProgress progress = new ImportProgress();
    DocumentTarget rejectingOne =
        new RecordingTarget() {
          @Override
          public void write(List<SolrInputDocument> batch) {
            progress.failed("p0-0", "rejected");
            progress.written(batch.size() - 1L);
          }
        };

    ImportJob job =
        new ImportJob(
            settings(Long.MAX_VALUE, 10), new PagedSource(1, 10, 10), rejectingOne, progress);
    job.run();

    assertThat(progress.state()).isEqualTo(State.COMPLETED_WITH_FAILURES);
  }

  @Test
  void aSourceThatFailsFailsTheImport() {
    DocumentSource broken =
        new PagedSource(1, 10, 10) {
          @Override
          public List<Partition> partitions() {
            return List.of(
                consumer -> {
                  throw new IllegalStateException("source is gone");
                });
          }
        };

    ImportJob job =
        new ImportJob(
            settings(Long.MAX_VALUE, 10), broken, new RecordingTarget(), new ImportProgress());
    job.run();

    assertThat(job.progress().state()).isEqualTo(State.FAILED);
    assertThat(job.progress().progress()).containsEntry("error", "source is gone");
  }

  @Test
  void anAbortedImportStopsReadingAndSaysSo() {
    RecordingTarget target = new RecordingTarget();
    ImportJob[] job = new ImportJob[1];
    DocumentSource abortingAfterFirstPage =
        new PagedSource(1, 1000, 10) {
          @Override
          public List<Partition> partitions() {
            return List.of(
                consumer -> {
                  consumer.accept(page("p0", 0, 10));
                  job[0].abort();
                  consumer.accept(page("p0", 10, 20));
                });
          }
        };

    job[0] =
        new ImportJob(
            settings(Long.MAX_VALUE, 10), abortingAfterFirstPage, target, new ImportProgress());
    job[0].run();

    assertThat(job[0].progress().state()).isEqualTo(State.ABORTED);
    assertThat(target.ids).hasSizeLessThanOrEqualTo(10);
  }

  private static ImportSettings settings(long maxDocs, int pageSize) {
    return new ImportSettings(maxDocs, pageSize, 3, 2, 7, 0, Mode.STRICT, false, false);
  }

  private static List<SolrInputDocument> page(String partition, int from, int to) {
    return IntStream.range(from, to)
        .mapToObj(
            i -> {
              SolrInputDocument document = new SolrInputDocument();
              document.setField("id", partition + "-" + i);
              return document;
            })
        .toList();
  }

  private static class PagedSource implements DocumentSource {
    private final int partitions;
    private final int perPartition;
    private final int pageSize;

    PagedSource(int partitions, int perPartition, int pageSize) {
      this.partitions = partitions;
      this.perPartition = perPartition;
      this.pageSize = pageSize;
    }

    @Override
    public List<Partition> partitions() {
      return IntStream.range(0, partitions).mapToObj(p -> partition("p" + p)).toList();
    }

    private Partition partition(String name) {
      return consumer -> {
        for (int from = 0; from < perPartition; from += pageSize) {
          if (!consumer.accept(page(name, from, Math.min(perPartition, from + pageSize)))) {
            return;
          }
        }
      };
    }

    @Override
    public long expected() {
      return (long) partitions * perPartition;
    }

    @Override
    public void close() {}
  }

  private static class RecordingTarget implements DocumentTarget {
    final Queue<Object> ids = new ConcurrentLinkedQueue<>();

    @Override
    public void clean() {}

    @Override
    public void write(List<SolrInputDocument> batch) {
      batch.forEach(document -> ids.add(document.getFieldValue("id")));
    }

    @Override
    public void commit() {}

    @Override
    public void close() {}
  }
}
