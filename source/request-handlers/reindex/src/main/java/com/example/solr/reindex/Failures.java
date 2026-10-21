package com.example.solr.reindex;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

final class Failures {

  private Failures() {}

  static String describe(CompletableFuture<?> result) {
    try {
      result.join();
      return "";
    } catch (RuntimeException e) {
      return describe(e);
    }
  }

  static String describe(Throwable error) {
    List<String> chain = new ArrayList<>();
    for (Throwable cause = error; cause != null && chain.size() < 5; cause = cause.getCause()) {
      if (cause instanceof CompletionException || cause instanceof ExecutionException) {
        continue;
      }
      chain.add(cause.getClass().getSimpleName() + ": " + cause.getMessage());
    }
    return String.join(" <- ", chain);
  }
}
