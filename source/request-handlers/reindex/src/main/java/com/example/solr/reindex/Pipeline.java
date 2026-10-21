package com.example.solr.reindex;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Stream;

final class Pipeline {

  private static final long POLL_MILLIS = 50;

  private Pipeline() {}

  @FunctionalInterface
  interface Source<T> {
    Optional<T> next() throws Exception;
  }

  @FunctionalInterface
  interface Sink<T> {
    void accept(T item) throws Exception;
  }

  static <T> CompletableFuture<Void> run(
      List<Source<T>> sources,
      int consumers,
      Sink<T> sink,
      Executor producerExecutor,
      Executor consumerExecutor,
      Cancellation cancellation) {
    BlockingQueue<T> queue = new ArrayBlockingQueue<>(Math.max(1, consumers));
    Semaphore inFlight = new Semaphore(Math.max(2, consumers * 2));
    AtomicBoolean drained = new AtomicBoolean();
    CompletableFuture<?>[] producers =
        sources.stream()
            .map(
                source ->
                    CompletableFuture.runAsync(
                        guarded(() -> pump(source, queue, inFlight, cancellation), cancellation),
                        producerExecutor))
            .toArray(CompletableFuture[]::new);
    CompletableFuture<Void> produced =
        CompletableFuture.allOf(producers).whenComplete((ignored, error) -> drained.set(true));
    CompletableFuture<?>[] sinks =
        IntStream.range(0, consumers)
            .mapToObj(
                i ->
                    CompletableFuture.runAsync(
                        guarded(
                            () -> drain(queue, drained, inFlight, sink, cancellation),
                            cancellation),
                        consumerExecutor))
            .toArray(CompletableFuture[]::new);
    return CompletableFuture.allOf(
            Stream.concat(Stream.of(produced), Stream.of(sinks)).toArray(CompletableFuture[]::new))
        .handle(
            (ignored, error) -> {
              if (error != null) {
                cancellation.fail(error instanceof CompletionException ? error.getCause() : error);
              }
              cancellation.throwIfCancelled();
              return null;
            });
  }

  private static <T> void pump(
      Source<T> source, BlockingQueue<T> queue, Semaphore inFlight, Cancellation cancellation)
      throws Exception {
    while (acquire(inFlight, cancellation)) {
      Optional<T> item = next(source, cancellation);
      if (item.isEmpty()) {
        inFlight.release();
        return;
      }
      while (!queue.offer(item.get(), POLL_MILLIS, TimeUnit.MILLISECONDS)) {
        if (cancellation.cancelled()) {
          inFlight.release();
          return;
        }
      }
    }
  }

  private static boolean acquire(Semaphore inFlight, Cancellation cancellation)
      throws InterruptedException {
    while (!inFlight.tryAcquire(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
      if (cancellation.cancelled()) {
        return false;
      }
    }
    return true;
  }

  private static <T> Optional<T> next(Source<T> source, Cancellation cancellation)
      throws Exception {
    return cancellation.cancelled() ? Optional.empty() : source.next();
  }

  private static <T> void drain(
      BlockingQueue<T> queue,
      AtomicBoolean drained,
      Semaphore inFlight,
      Sink<T> sink,
      Cancellation cancellation)
      throws Exception {
    while (!cancellation.cancelled()) {
      boolean finished = drained.get();
      T item = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS);
      if (item != null) {
        try {
          sink.accept(item);
        } finally {
          inFlight.release();
        }
      } else if (finished) {
        return;
      }
    }
  }

  private static Runnable guarded(Task task, Cancellation cancellation) {
    return () -> {
      try {
        task.run();
      } catch (Exception | Error e) {
        cancellation.fail(e);
        throw new CompletionException(e);
      }
    };
  }

  @FunctionalInterface
  private interface Task {
    void run() throws Exception;
  }
}
