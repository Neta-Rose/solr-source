package com.example.solr.reindex;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
import org.apache.solr.client.solrj.request.GenericSolrRequest;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class Rpc {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

  private static final int ATTEMPTS = 4;

  private final HttpJettySolrClient client;
  private final Executor io;
  private final String handler;
  private final Runnable onUse;

  Rpc(HttpJettySolrClient client, Executor io, String handler) {
    this(client, io, handler, () -> {});
  }

  Rpc(HttpJettySolrClient client, Executor io, String handler, Runnable onUse) {
    this.client = client;
    this.io = io;
    this.handler = handler;
    this.onUse = onUse;
  }

  CompletableFuture<NamedList<Object>> call(
      CoreRef target, Command command, ModifiableSolrParams params) {
    ModifiableSolrParams request = new ModifiableSolrParams(params);
    request.set(Wire.COMMAND, command.wireName());
    request.set("distrib", false);
    return command.idempotent()
        ? CompletableFuture.supplyAsync(() -> withRetries(() -> send(target, handler, request)), io)
        : post(target, handler, request);
  }

  NamedList<Object> callSync(CoreRef target, Command command, ModifiableSolrParams params) {
    return join(call(target, command, params));
  }

  CompletableFuture<NamedList<Object>> post(
      CoreRef target, String path, ModifiableSolrParams params) {
    return CompletableFuture.supplyAsync(() -> send(target, path, params), io);
  }

  NamedList<Object> admin(String baseUrl, String path, ModifiableSolrParams params) {
    return join(
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return client.requestWithBaseUrl(
                    baseUrl, new GenericSolrRequest(SolrRequest.METHOD.POST, path, params), null);
              } catch (SolrServerException | IOException e) {
                throw new CompletionException(
                    new IOException("Request " + path + " at " + baseUrl + " failed", e));
              }
            },
            io));
  }

  static Map<String, Object> map(NamedList<?> list) {
    Map<String, Object> map = new LinkedHashMap<>();
    list.forEach((key, value) -> map.put(key, value));
    return map;
  }

  static <T> T join(CompletableFuture<T> future) {
    try {
      return future.join();
    } catch (CompletionException e) {
      throw e.getCause() instanceof RuntimeException runtime ? runtime : e;
    }
  }

  private static NamedList<Object> withRetries(Supplier<NamedList<Object>> attempt) {
    for (int failures = 0; ; failures++) {
      try {
        return attempt.get();
      } catch (RuntimeException e) {
        if (failures + 1 >= ATTEMPTS || !retryable(e)) {
          throw e;
        }
        log.info("Retrying a reindex call after: {}", Failures.describe(e));
        Sleeps.sleep(
            Duration.ofMillis((200L << failures) + ThreadLocalRandom.current().nextLong(100)));
      }
    }
  }

  private static boolean retryable(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SolrException solr) {
        return solr.code() >= ErrorCode.SERVER_ERROR.code;
      }
      if (cause instanceof IOException) {
        return true;
      }
    }
    return false;
  }

  private NamedList<Object> send(CoreRef target, String path, ModifiableSolrParams params) {
    onUse.run();
    try {
      return client.requestWithBaseUrl(
          target.baseUrl(),
          new GenericSolrRequest(SolrRequest.METHOD.POST, path, params).setRequiresCollection(true),
          target.core());
    } catch (SolrServerException | IOException e) {
      throw new CompletionException(
          new IOException(
              "Request " + path + " to " + target.core() + " at " + target.baseUrl() + " failed",
              e));
    }
  }
}
