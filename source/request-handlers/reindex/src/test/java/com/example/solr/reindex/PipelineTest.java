package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class PipelineTest {

  private final ExecutorService producers = Executors.newVirtualThreadPerTaskExecutor();
  private final ExecutorService consumers = Executors.newFixedThreadPool(4);

  @AfterEach
  void shutdown() throws InterruptedException {
    producers.shutdownNow();
    consumers.shutdownNow();
    consumers.awaitTermination(5, TimeUnit.SECONDS);
  }

  @Property(tries = 30)
  void everyItemIsConsumedExactlyOnce(
      @ForAll @IntRange(min = 1, max = 8) int sources,
      @ForAll @IntRange(min = 0, max = 300) int perSource,
      @ForAll @IntRange(min = 1, max = 4) int workers) {
    Set<Integer> seen = ConcurrentHashMap.newKeySet();
    AtomicInteger duplicates = new AtomicInteger();
    Rpc.join(
        Pipeline.run(
            IntStream.range(0, sources).mapToObj(s -> counting(s * 1000, perSource)).toList(),
            workers,
            item -> {
              if (!seen.add(item)) {
                duplicates.incrementAndGet();
              }
            },
            producers,
            consumers,
            new Cancellation()));
    assertThat(seen).hasSize(sources * perSource);
    assertThat(duplicates).hasValue(0);
  }

  @Test
  @Timeout(10)
  void aFailingConsumerFailsTheRunAndStopsProducers() {
    Cancellation cancellation = new Cancellation();
    AtomicInteger produced = new AtomicInteger();
    Pipeline.Source<Integer> endless = () -> Optional.of(produced.incrementAndGet());
    assertThatThrownBy(
            () ->
                Rpc.join(
                    Pipeline.<Integer>run(
                        List.of(endless, endless),
                        2,
                        item -> {
                          if (item > 50) {
                            throw new IllegalStateException("boom");
                          }
                        },
                        producers,
                        consumers,
                        cancellation)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("boom");
    assertThat(cancellation.cancelled()).isTrue();
  }

  @Test
  @Timeout(10)
  void aFailingProducerFailsTheRun() {
    Pipeline.Source<Integer> broken =
        () -> {
          throw new java.io.IOException("source down");
        };
    assertThatThrownBy(
            () ->
                Rpc.join(
                    Pipeline.run(
                        List.of(counting(0, 10), broken),
                        2,
                        item -> {},
                        producers,
                        consumers,
                        new Cancellation())))
        .hasRootCauseMessage("source down");
  }

  @Test
  @Timeout(10)
  void externalAbortEndsTheRunPromptly() throws InterruptedException {
    Cancellation cancellation = new Cancellation();
    Pipeline.Source<Integer> endless = () -> Optional.of(1);
    var run =
        Pipeline.<Integer>run(
            List.of(endless), 1, item -> Thread.sleep(1), producers, consumers, cancellation);
    Thread.sleep(Duration.ofMillis(100));
    cancellation.abort("stop");
    assertThatThrownBy(() -> Rpc.join(run)).hasMessage("stop");
  }

  @Test
  void noSourcesCompletesImmediately() {
    Rpc.join(
        Pipeline.<Integer>run(
            Collections.emptyList(), 2, item -> {}, producers, consumers, new Cancellation()));
  }

  private static Pipeline.Source<Integer> counting(int start, int count) {
    AtomicInteger next = new AtomicInteger(start);
    return () -> {
      int value = next.getAndIncrement();
      return value < start + count ? Optional.of(value) : Optional.empty();
    };
  }
}
