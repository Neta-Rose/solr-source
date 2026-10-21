package com.example.solr.reindex;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

final class Cancellation {

  private final AtomicReference<Throwable> failure = new AtomicReference<>();

  boolean cancelled() {
    return failure.get() != null;
  }

  void fail(Throwable cause) {
    failure.compareAndSet(null, cause);
  }

  void abort(String reason) {
    fail(new CancellationException(reason));
  }

  void throwIfCancelled() {
    Throwable cause = failure.get();
    if (cause == null) {
      return;
    }
    if (cause instanceof RuntimeException runtime) {
      throw runtime;
    }
    if (cause instanceof Error error) {
      throw error;
    }
    throw new IllegalStateException(cause.getMessage(), cause);
  }
}
