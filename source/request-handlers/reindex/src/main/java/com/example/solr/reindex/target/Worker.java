package com.example.solr.reindex.target;

import com.example.solr.reindex.ReindexRequest;
import com.example.solr.reindex.ReindexRequest.Mode;
import com.example.solr.reindex.cluster.Clusters.Cluster;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.CursorMarkParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.params.UpdateParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.schema.IndexSchema;

/**
 * Copies one source shard into the target collection, page by page from a pinned source snapshot.
 * Reprocess writes every document; repair writes only those missing or older on the target, each
 * guarded by Solr's optimistic concurrency so a concurrent target write always wins.
 */
public final class Worker implements Runnable {

  public static final String HANDLER = "/reindex";
  private static final String NEWER = "reindex.newer.";
  private static final String SEPARATOR = "\u001f";

  /** Which source core and snapshot a worker reads, and where it starts. */
  public record Assignment(
      String job,
      String shard,
      String baseUrl,
      String core,
      String snapshot,
      boolean nested,
      boolean fresh,
      String cursor) {

    public static Assignment of(SolrParams params) {
      return new Assignment(
          params.required().get("job"),
          params.required().get("shard"),
          params.required().get("baseUrl"),
          params.required().get("core"),
          params.required().get("snapshot"),
          params.getBool("nested", false),
          params.getBool("fresh", false),
          params.get("cursor", CursorMarkParams.CURSOR_MARK_START));
    }

    public ModifiableSolrParams toParams() {
      ModifiableSolrParams params = new ModifiableSolrParams();
      params.set("job", job);
      params.set("shard", shard);
      params.set("baseUrl", baseUrl);
      params.set("core", core);
      params.set("snapshot", snapshot);
      params.set("nested", nested);
      params.set("fresh", fresh);
      params.set("cursor", cursor);
      return params;
    }
  }

  private final Assignment assignment;
  private final ReindexRequest request;
  private final Cluster source;
  private final Cluster target;
  private final String collection;
  private final IndexSchema schema;
  private final Executor executor;
  private final BooleanSupplier wanted;
  private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
  private volatile String cursor;
  private volatile String state = "RUNNING";
  private volatile String error = "";
  private volatile boolean aborted;

  public Worker(
      Assignment assignment,
      ReindexRequest request,
      Cluster source,
      Cluster target,
      String collection,
      IndexSchema schema,
      Executor executor,
      BooleanSupplier wanted) {
    this.assignment = assignment;
    this.request = request;
    this.source = source;
    this.target = target;
    this.collection = collection;
    this.schema = schema;
    this.executor = executor;
    this.wanted = wanted;
    this.cursor = assignment.cursor();
  }

  @Override
  public void run() {
    try {
      Semaphore writers = new Semaphore(request.writers());
      CompletableFuture<Void> written = CompletableFuture.completedFuture(null);
      String mark = assignment.cursor();
      while (!aborted && !written.isCompletedExceptionally()) {
        if (!wanted.getAsBoolean()) {
          abort();
          break;
        }
        QueryResponse page = sourcePage(mark);
        String next = page.getNextCursorMark();
        List<SolrInputDocument> changes = changes(page.getResults());
        writers.acquire();
        CompletableFuture<Void> write =
            CompletableFuture.runAsync(() -> write(changes), executor)
                .whenComplete((ignored, failure) -> writers.release());
        written = CompletableFuture.allOf(written, write).thenRun(() -> cursor = next);
        if (next.equals(mark)) {
          break;
        }
        mark = next;
      }
      written.join();
      state = aborted ? "ABORTED" : "DONE";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail(e);
    } catch (RuntimeException e) {
      fail(e);
    }
  }

  public void abort() {
    aborted = true;
  }

  public Map<String, Object> status() {
    Map<String, Object> status = new LinkedHashMap<>();
    status.put("state", state);
    status.put("cursor", cursor);
    counts.forEach((name, count) -> status.put(name, count.sum()));
    if (!error.isEmpty()) {
      status.put("error", error);
    }
    return status;
  }

  private QueryResponse sourcePage(String mark) {
    ModifiableSolrParams params = scope();
    params.set("command", "snapshot.select");
    params.set("snapshot", assignment.snapshot());
    params.set(CommonParams.SORT, schema.getUniqueKeyField().getName() + " asc");
    params.set(CommonParams.ROWS, request.batchSize());
    params.set(CursorMarkParams.CURSOR_MARK_PARAM, mark);
    params.set(CommonParams.DISTRIB, false);
    QueryResponse page =
        query(source.post(assignment.baseUrl(), assignment.core(), HANDLER, params));
    count("read", page.getResults().size());
    return page;
  }

  private ModifiableSolrParams scope() {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(CommonParams.Q, request.query());
    request.filters().forEach(filter -> params.add(CommonParams.FQ, filter));
    if (assignment.nested()) {
      params.add(CommonParams.FQ, "-" + IndexSchema.NEST_PATH_FIELD_NAME + ":*");
    }
    params.set(CommonParams.FL, fieldList());
    return params;
  }

  private String fieldList() {
    return "*,"
        + CommonParams.VERSION_FIELD
        + (assignment.nested() ? ",[child limit=-1]" : "")
        + IntStream.range(0, request.newer().size())
            .mapToObj(i -> "," + NEWER + i + ":" + request.newer().get(i))
            .collect(Collectors.joining());
  }

  private List<SolrInputDocument> changes(List<SolrDocument> page) {
    if (request.mode() != Mode.REPAIR) {
      return page.stream().map(this::input).toList();
    }
    Map<Object, SolrDocument> current = targetDocuments(page);
    return page.stream()
        .map(doc -> decide(doc, current.get(id(doc))))
        .flatMap(Optional::stream)
        .toList();
  }

  private Optional<SolrInputDocument> decide(SolrDocument wanted, SolrDocument current) {
    if (current == null) {
      count("missing", 1);
      return Optional.of(versioned(wanted, -1));
    }
    if (canonical(wanted).equals(canonical(current))) {
      count("identical", 1);
      return Optional.empty();
    }
    if (!request.newer().isEmpty() && compareNewer(wanted, current) <= 0) {
      count("targetNewer", 1);
      return Optional.empty();
    }
    count("differing", 1);
    return Optional.of(
        versioned(
            wanted, ((Number) current.getFieldValue(CommonParams.VERSION_FIELD)).longValue()));
  }

  private Map<Object, SolrDocument> targetDocuments(List<SolrDocument> page) {
    ModifiableSolrParams params = scope();
    params.set(CommonParams.Q, "*:*");
    params.set(
        "reindex.ids",
        page.stream().map(doc -> id(doc).toString()).collect(Collectors.joining(SEPARATOR)));
    params.set("reindex.separator", SEPARATOR);
    params.add(
        CommonParams.FQ,
        "{!terms f="
            + schema.getUniqueKeyField().getName()
            + " separator=$reindex.separator v=$reindex.ids}");
    params.set(CommonParams.ROWS, page.size());
    return query(target.call(collection, new QueryRequest(params, SolrRequest.METHOD.POST)))
        .getResults()
        .stream()
        .collect(Collectors.toMap(this::id, Function.identity()));
  }

  private int compareNewer(SolrDocument wanted, SolrDocument current) {
    return IntStream.range(0, request.newer().size())
        .map(i -> Double.compare(newer(wanted, i), newer(current, i)))
        .filter(order -> order != 0)
        .findFirst()
        .orElse(0);
  }

  private void write(List<SolrInputDocument> docs) {
    if (docs.isEmpty() || request.dryRun()) {
      return;
    }
    UpdateRequest update = new UpdateRequest();
    update.add(docs);
    request.chain().ifPresent(chain -> update.setParam(UpdateParams.UPDATE_CHAIN, chain));
    if (request.mode() == Mode.REPAIR) {
      update.setParam(CommonParams.FAIL_ON_VERSION_CONFLICTS, "false");
    } else if (assignment.fresh()) {
      update.setParam(UpdateParams.OVERWRITE, "false");
    }
    target.call(collection, update);
    count("written", docs.size());
  }

  private SolrInputDocument versioned(SolrDocument doc, long version) {
    SolrInputDocument input = input(doc);
    input.setField(CommonParams.VERSION_FIELD, version);
    return input;
  }

  private SolrInputDocument input(SolrDocument doc) {
    SolrInputDocument input = new SolrInputDocument();
    doc.forEach(
        (name, value) -> {
          if (copied(name)) {
            input.setField(
                name, value instanceof SolrDocument child ? input(child) : inputs(value));
          }
        });
    Optional.ofNullable(doc.getChildDocuments())
        .ifPresent(children -> children.forEach(child -> input.addChildDocument(input(child))));
    return input;
  }

  private Object inputs(Object value) {
    return value instanceof Collection<?> values
        ? values.stream()
            .map(v -> v instanceof SolrDocument child ? input(child) : v)
            .collect(Collectors.toCollection(ArrayList::new))
        : value;
  }

  private Map<String, Object> canonical(SolrDocument doc) {
    Map<String, Object> fields = new LinkedHashMap<>();
    doc.forEach(
        (name, value) -> {
          if (copied(name) && !request.ignored().contains(name)) {
            fields.put(name, comparable(value));
          }
        });
    Optional.ofNullable(doc.getChildDocuments())
        .ifPresent(children -> fields.put("", children.stream().map(this::canonical).toList()));
    return fields;
  }

  private Object comparable(Object value) {
    if (value instanceof Collection<?> values) {
      return values.stream().map(this::comparable).toList();
    }
    if (value instanceof SolrDocument child) {
      return canonical(child);
    }
    return value instanceof byte[] bytes ? ByteBuffer.wrap(bytes) : value;
  }

  private boolean copied(String name) {
    return !name.equals(CommonParams.VERSION_FIELD)
        && !name.startsWith(NEWER)
        && !name.equals(IndexSchema.ROOT_FIELD_NAME)
        && !name.startsWith("_nest_")
        && (schema.getFieldOrNull(name) == null || schema.getCopySources(name).isEmpty());
  }

  private Object id(SolrDocument doc) {
    return doc.getFieldValue(schema.getUniqueKeyField().getName());
  }

  private static double newer(SolrDocument doc, int i) {
    return doc.getFieldValue(NEWER + i) instanceof Number n
        ? n.doubleValue()
        : Double.NEGATIVE_INFINITY;
  }

  private static QueryResponse query(NamedList<Object> response) {
    QueryResponse query = new QueryResponse();
    query.setResponse(response);
    return query;
  }

  private void count(String name, long n) {
    counts.computeIfAbsent(name, k -> new LongAdder()).add(n);
  }

  private void fail(Exception e) {
    error = Coordinator.describe(e);
    state = "FAILED";
  }
}
