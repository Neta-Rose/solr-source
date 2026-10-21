package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.ExecutorUtil;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SolrNamedThreadFactory;
import org.apache.solr.core.SolrCore;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.util.RefCounted;

final class ReprocessShard {

  private static final int ID_PAGE = 10_000;
  private static final int SAMPLE = 20;
  private static final int MAX_RECHECK = 100_000;

  private final SolrCore core;
  private final PhaseSpec spec;
  private final Rpc source;
  private final Executor io;
  private final Cancellation cancellation;
  private final Progress progress;
  private final CasWriter writer;

  ReprocessShard(
      SolrCore core,
      PhaseSpec spec,
      Rpc source,
      Executor io,
      Cancellation cancellation,
      Progress progress) {
    this.core = core;
    this.spec = spec;
    this.source = source;
    this.io = io;
    this.cancellation = cancellation;
    this.progress = progress;
    this.writer = new CasWriter(core, spec.request().chain());
  }

  Map<String, Object> run() throws IOException {
    return switch (spec.phase()) {
      case MARK -> Map.of("mark", writer.mark());
      case COPY -> stream(spec.before(), spec.marks().copy(), spec::scope);
      case CATCH_UP ->
          stream(
              spec.after(),
              spec.marks().converge(),
              part ->
                  spec.scope(part)
                      .withFilter(
                          CommonParams.VERSION_FIELD
                              + ":{"
                              + spec.before().get(part.slice()).maxVersion()
                              + " TO *]"));
      case SWEEP -> sweep();
      case VERIFY -> verify();
      case DIFF -> diff();
      default -> throw new IllegalArgumentException("Not a reprocess phase: " + spec.phase());
    };
  }

  private Map<String, Object> stream(
      Map<String, SnapshotRef> snapshots, long mark, Function<Plan.SourcePart, ScopeSpec> scopes) {
    int threads = spec.request().threads();
    ExecutorService writers =
        ExecutorUtil.newMDCAwareFixedThreadPool(
            threads, new SolrNamedThreadFactory("reindex-write"));
    try {
      List<Pipeline.Source<List<SolrInputDocument>>> pages =
          spec.parts().stream()
              .flatMap(part -> pagers(snapshots.get(part.slice()), scopes.apply(part)))
              .toList();
      Rpc.join(
          Pipeline.run(
              pages,
              threads,
              documents -> progress.record(writer.upsert(documents, mark)),
              io,
              writers,
              cancellation));
    } finally {
      ExecutorUtil.shutdownAndAwaitTermination(writers);
    }
    return progress.toMap();
  }

  private Stream<Pipeline.Source<List<SolrInputDocument>>> pagers(
      SnapshotRef snapshot, ScopeSpec scope) {
    NamedList<Object> response =
        source.callSync(
            snapshot.core(),
            Command.SOURCE_SCOPE,
            scope
                .writeTo(params(snapshot))
                .add(Wire.SLICES, Integer.toString(spec.request().slices())));
    @SuppressWarnings("unchecked")
    List<List<Number>> slices = (List<List<Number>>) response.get(Wire.SLICES);
    return slices.stream()
        .map(range -> pager(snapshot, scope, range.get(0).intValue(), range.get(1).intValue()));
  }

  private Pipeline.Source<List<SolrInputDocument>> pager(
      SnapshotRef snapshot, ScopeSpec scope, int from, int to) {
    int[] cursor = {from};
    return () -> {
      if (cursor[0] < 0) {
        return Optional.empty();
      }
      ModifiableSolrParams params = scope.writeTo(params(snapshot));
      params.set(Wire.FROM, from);
      params.set(Wire.TO, to);
      params.set(Wire.CURSOR, cursor[0]);
      params.set(Wire.MAX, spec.request().batchSize());
      NamedList<Object> page = source.callSync(snapshot.core(), Command.SOURCE_DOCS, params);
      cursor[0] = ((Number) page.get(Wire.NEXT)).intValue();
      @SuppressWarnings("unchecked")
      List<SolrInputDocument> documents = (List<SolrInputDocument>) page.get(Wire.DOCS);
      progress.fetched.add(documents.size());
      return Optional.of(documents);
    };
  }

  private Map<String, Object> sweep() throws IOException {
    Reconcile.Marks marks = spec.marks();
    Batch<IdVersion> deletes =
        new Batch<>(
            spec.request().batchSize(),
            batch -> progress.recordDeletes(writer.delete(batch, v -> !marks.liveOnTarget(v))));
    Batch<String> fills = new Batch<>(spec.request().batchSize(), this::fill);
    try (TargetIds target = new TargetIds(core, targetScope())) {
      Reconcile.join(target.iterator(), ids(spec.before()), ids(spec.after()))
          .forEach(
              row -> {
                cancellation.throwIfCancelled();
                progress.compared.increment();
                if (marks.shouldDelete(row)) {
                  deletes.add(new IdVersion(row.id(), row.target().orElseThrow()));
                } else if (marks.missing(row)) {
                  fills.add(row.id());
                }
              });
    }
    deletes.flush();
    fills.flush();
    return progress.toMap();
  }

  private void fill(List<String> ids) {
    List<String> candidates = ids.stream().filter(id -> !deletedLive(id)).toList();
    Set<String> present = existing(candidates, spec.after());
    List<String> wanted = candidates.stream().filter(present::contains).toList();
    if (wanted.isEmpty()) {
      return;
    }
    List<SolrInputDocument> documents = fetch(wanted, spec.after());
    progress.fetched.add(documents.size());
    try {
      progress.record(writer.upsert(documents, spec.marks().converge()));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private Map<String, Object> verify() throws IOException {
    Reconcile.Marks marks = spec.marks();
    return findings(
        ids(spec.after()),
        marks::shouldDelete,
        row -> marks.missing(row) && !deletedLive(row.id()),
        spec.after());
  }

  private Map<String, Object> diff() throws IOException {
    Reconcile.DiffMarks marks = new Reconcile.DiffMarks(spec.marks().copy());
    return findings(List.<IdVersion>of().iterator(), marks::extra, marks::missing, spec.before());
  }

  private Map<String, Object> findings(
      Iterator<IdVersion> after,
      Predicate<Reconcile.Row> extraRow,
      Predicate<Reconcile.Row> missingRow,
      Map<String, SnapshotRef> authority)
      throws IOException {
    List<String> suspects = new ArrayList<>();
    Findings missing = new Findings();
    Findings extra = new Findings();
    Batch<String> candidates =
        new Batch<>(
            ID_PAGE,
            batch ->
                existing(batch, authority)
                    .forEach(
                        id -> {
                          if (suspects.size() < MAX_RECHECK) {
                            suspects.add(id);
                          } else {
                            missing.add(id);
                          }
                        }));
    try (TargetIds target = new TargetIds(core, targetScope())) {
      Reconcile.join(target.iterator(), ids(spec.before()), after)
          .forEach(
              row -> {
                cancellation.throwIfCancelled();
                progress.compared.increment();
                if (extraRow.test(row)) {
                  extra.add(row.id());
                } else if (missingRow.test(row)) {
                  candidates.add(row.id());
                }
              });
    }
    candidates.flush();
    missing.addAll(stillMissing(suspects, authority));
    Map<String, Object> result = new LinkedHashMap<>(progress.toMap());
    result.put("missing", missing.count);
    result.put("extra", extra.count);
    result.put("missingSample", missing.sample);
    result.put("extraSample", extra.sample);
    return result;
  }

  private List<String> stillMissing(List<String> suspects, Map<String, SnapshotRef> authority) {
    if (suspects.isEmpty()) {
      return List.of();
    }
    sleep(spec.request().settle());
    List<String> absent =
        suspects.stream()
            .filter(id -> writer.currentVersion(id).filter(version -> version > 0).isEmpty())
            .filter(id -> !deletedLive(id))
            .toList();
    Set<String> present = new HashSet<>();
    for (int from = 0; from < absent.size(); from += ID_PAGE) {
      present.addAll(
          existing(absent.subList(from, Math.min(absent.size(), from + ID_PAGE)), authority));
    }
    return absent.stream().filter(present::contains).toList();
  }

  private static void sleep(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("Interrupted");
    }
  }

  private ScopeSpec targetScope() {
    return spec.request().scope(Optional.empty(), Optional.empty());
  }

  private boolean deletedLive(String id) {
    return writer
        .currentVersion(id)
        .filter(version -> version < 0 && spec.marks().liveOnTarget(version))
        .isPresent();
  }

  private Iterator<IdVersion> ids(Map<String, SnapshotRef> snapshots) {
    if (snapshots.isEmpty()) {
      return List.<IdVersion>of().iterator();
    }
    return SortedIds.merge(
        spec.parts().stream()
            .map(
                part -> {
                  SnapshotRef snapshot = snapshots.get(part.slice());
                  ScopeSpec scope = spec.scope(part);
                  return SortedIds.paged(cursor -> remoteIds(snapshot, scope, cursor));
                })
            .toList());
  }

  private IdPages.Page remoteIds(SnapshotRef snapshot, ScopeSpec scope, Optional<String> after) {
    ModifiableSolrParams params = scope.writeTo(params(snapshot));
    params.set(Wire.MAX, ID_PAGE);
    after.ifPresent(cursor -> params.set(Wire.AFTER, cursor));
    NamedList<Object> response = source.callSync(snapshot.core(), Command.SOURCE_IDS, params);
    @SuppressWarnings("unchecked")
    List<List<?>> encoded = (List<List<?>>) response.get(Wire.IDS);
    @SuppressWarnings("unchecked")
    List<IdVersion> page =
        IdVersion.decode((List<String>) encoded.get(0), (List<Long>) encoded.get(1));
    return new IdPages.Page(page, Optional.ofNullable((String) response.get(Wire.NEXT)));
  }

  private Set<String> existing(Collection<String> ids, Map<String, SnapshotRef> snapshots) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    Set<String> found = new HashSet<>();
    snapshots.values().stream()
        .map(SnapshotRef::core)
        .distinct()
        .map(
            sourceCore -> {
              ModifiableSolrParams params = new ModifiableSolrParams();
              ids.forEach(id -> params.add(Wire.IDS, id));
              return source.call(sourceCore, Command.SOURCE_EXISTS, params);
            })
        .toList()
        .forEach(
            future -> {
              @SuppressWarnings("unchecked")
              List<String> present = (List<String>) Rpc.join(future).get(Wire.IDS);
              found.addAll(present);
            });
    return found;
  }

  private List<SolrInputDocument> fetch(List<String> ids, Map<String, SnapshotRef> snapshots) {
    List<SolrInputDocument> documents = new ArrayList<>();
    snapshots.values().stream()
        .map(
            snapshot -> {
              ModifiableSolrParams params = params(snapshot);
              ids.forEach(id -> params.add(Wire.IDS, id));
              return source.call(snapshot.core(), Command.SOURCE_FETCH, params);
            })
        .toList()
        .forEach(
            future -> {
              @SuppressWarnings("unchecked")
              List<SolrInputDocument> found =
                  (List<SolrInputDocument>) Rpc.join(future).get(Wire.DOCS);
              documents.addAll(found);
            });
    return documents;
  }

  private static ModifiableSolrParams params(SnapshotRef snapshot) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.SNAPSHOT, snapshot.id());
    return params;
  }

  private static final class TargetIds implements Closeable {
    private final RefCounted<SolrIndexSearcher> searcher;
    private final Scope scope;

    TargetIds(SolrCore core, ScopeSpec spec) throws IOException {
      this.searcher = core.getSearcher();
      try (CoreRequest parser = new CoreRequest(core, spec.asQueryParams())) {
        this.scope = Scope.compute(searcher.get(), spec, parser);
      } catch (IOException | RuntimeException e) {
        searcher.decref();
        throw e;
      }
    }

    Iterator<IdVersion> iterator() {
      return SortedIds.paged(
          cursor -> {
            try {
              return IdPages.read(searcher.get(), scope::leafBits, cursor, ID_PAGE);
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          });
    }

    @Override
    public void close() {
      searcher.decref();
    }
  }

  private static final class Batch<T> {
    private final int size;
    private final Consumer<List<T>> flusher;
    private List<T> items = new ArrayList<>();

    Batch(int size, IoConsumer<List<T>> flusher) {
      this.size = size;
      this.flusher =
          items -> {
            try {
              flusher.accept(items);
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          };
    }

    void add(T item) {
      items.add(item);
      if (items.size() >= size) {
        flush();
      }
    }

    void flush() {
      if (!items.isEmpty()) {
        List<T> full = items;
        items = new ArrayList<>();
        flusher.accept(full);
      }
    }
  }

  @FunctionalInterface
  private interface IoConsumer<T> {
    void accept(T value) throws IOException;
  }

  private static final class Findings {
    private long count;
    private final List<String> sample = new ArrayList<>();

    void add(String id) {
      count++;
      if (sample.size() < SAMPLE) {
        sample.add(id);
      }
    }

    void addAll(Collection<String> ids) {
      ids.forEach(this::add);
    }
  }
}
