package com.example.solr.reindex;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
import org.apache.solr.client.solrj.request.GenericSolrRequest;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;

final class Rpc {

  private final HttpJettySolrClient client;
  private final Executor io;
  private final String handler;

  Rpc(HttpJettySolrClient client, Executor io, String handler) {
    this.client = client;
    this.io = io;
    this.handler = handler;
  }

  CompletableFuture<NamedList<Object>> call(
      CoreRef target, Command command, ModifiableSolrParams params) {
    ModifiableSolrParams request = new ModifiableSolrParams(params);
    request.set(Wire.COMMAND, command.wireName());
    request.set("distrib", false);
    return post(target, handler, request);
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

  private NamedList<Object> send(CoreRef target, String path, ModifiableSolrParams params) {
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
