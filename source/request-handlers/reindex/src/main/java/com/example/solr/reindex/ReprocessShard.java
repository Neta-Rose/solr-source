package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.lucene.index.Term;
import org.apache.solr.cloud.CloudDescriptor;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.ExecutorUtil;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SolrNamedThreadFactory;
import org.apache.solr.core.SolrCore;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.update.UpdateLog;
import org.apache.solr.util.RefCounted;

final class ReprocessShard {

  private static final int ID_PAGE = 50_000;
  private static final int SAMPLE = 20;
  private static final int MAX_RECHECK = 100_000;
  private static final long ABSENT = -1;
  private static final int WRITERS_PER_CORE = 2;
  private static final int DELETES_BY_QUERY_KEPT = 100;
  private static final Duration MAX_CLOCK_WAIT = Duration.ofMinutes(5);

  private final SolrCore core;
  private final PhaseSpec spec;
  private final Rpc source;
  private final Executor io;
  private final Cancellation cancellation;
  private final Progress progress;
  private final SourceSnapshots snapshots;
  private final CasWriter writer;

  ReprocessShard(
      SolrCore core,
      PhaseSpec spec,
      Rpc source,
      Executor io,
      Cancellation cancellation,
      Progress progress,
      SourceSnapshots snapshots) {
    this.core = core;
    this.spec = spec;
    this.source = source;
    this.io = io;
    this.cancellation = cancellation;
    this.progress = progress;
    this.snapshots = snapshots;
    this.writer = new CasWriter(core, spec.request().chain(), spec.request().skipFields());
  }

  Map<String, Object> run() throws IOException {
    return switch (spec.phase()) {
      case MARK -> mark();
      case COPY -> copy();
      case CONVERGE -> converge();
      case VERIFY -> verify();
      case DIFF -> diff();
      default -> throw new IllegalArgumentException("Not a reprocess phase: " + spec.phase());
    };
  }

  private Map<String, Object> mark() throws IOException {
    Instant deadline = Instant.now().plus(MAX_CLOCK_WAIT);
    writer.commitLocally();
    long indexed = indexedVersionCeiling();
    long mark = writer.mark();
    while (mark <= indexed) {
      if (Instant.now().isAfter(deadline)) {
        throw new SolrException(
            ErrorCode.SERVER_ERROR,
            "The clock of "
                + core.getName()
                + " is behind versions already in its index;"
                + " check clock synchronisation");
      }
      Sleeps.sleep(Duration.ofMillis(100), cancellation);
      mark = writer.mark();
    }
    writer.commitLocally();
    SourceSnapshot baseline = snapshots.pin(core, spec.request().lease());
    return Map.of("mark", mark, "baseline", baseline.id());
  }

  private long indexedVersionCeiling() throws IOException {
    SourceSnapshot probe = snapshots.pin(core, spec.request().lease());
    try {
      return probe.maxVersion();
    } finally {
      snapshots.release(probe.id());
    }
  }

  private Map<String, Object> copy() throws IOException {
    if (spec.inPlace()) {
      return copy(page -> writer.upsertExact(page));
    }
    Predicate<String> existedAtMark = existedAtBaseline();
    long mark = spec.marks().copy();
    try (CopyLedger ledger = CopyLedger.create(core, spec.job())) {
      Map<String, Object> result =
          copy(page -> writer.upsertSince(documents(page), mark, existedAtMark, ledger::record));
      ledger.seal();
      return result;
    } catch (IOException | RuntimeException e) {
      CopyLedger.discard(core, spec.job());
      throw e;
    }
  }

  private Map<String, Object> copy(PageWriter pageWriter) {
    int cores = Runtime.getRuntime().availableProcessors();
    int threads =
        Math.min(
            spec.request().threadsOr(Math.max(1, cores / replicasOnThisNode())),
            WRITERS_PER_CORE * cores);
    ExecutorService writers =
        ExecutorUtil.newMDCAwareFixedThreadPool(
            threads, new SolrNamedThreadFactory("reindex-write"));
    try {
      List<Pipeline.Source<List<StoredDocuments.Versioned>>> pages =
          spec.parts().stream()
              .flatMap(part -> pagers(spec.before().get(part.slice()), spec.scope(part)))
              .toList();
      Rpc.join(
          Pipeline.run(
              pages,
              threads,
              page -> progress.record(pageWriter.write(page)),
              io,
              writers,
              cancellation));
    } finally {
      ExecutorUtil.shutdownAndAwaitTermination(writers);
    }
    return progress.toMap();
  }

  private int replicasOnThisNode() {
    CloudDescriptor cloud = core.getCoreDescriptor().getCloudDescriptor();
    String node = core.getCoreContainer().getZkController().getNodeName();
    DocCollection collection =
        core.getCoreContainer()
            .getZkController()
            .getClusterState()
            .getCollection(cloud.getCollectionName());
    return Math.max(1, collection.getReplicasOnNode(node).size());
  }

  private Map<String, Object> converge() throws IOException {
    Reconcile.Marks marks = spec.marks();
    Predicate<String> deletedSinceMark = deletedSinceMark();
    Batch<IdVersion> refreshes =
        new Batch<>(spec.request().batchSize(), batch -> replaceFromAfter(batch));
    Batch<IdVersion> gone = new Batch<>(spec.request().batchSize(), this::deleteGone);
    try (CopyLedger.Reader copied = CopyLedger.open(core, spec.job());
        TargetIds target = TargetIds.committed(core, targetScope())) {
      Reconcile.join(target.iterator(io), ids(spec.before()), ids(spec.after()), copied)
          .forEach(
              row -> {
                cancellation.throwIfCancelled();
                progress.compared.increment();
                if (marks.refresh(row)) {
                  refreshes.add(new IdVersion(row.id(), row.target().orElseThrow()));
                } else if (marks.missing(row) && !deletedSinceMark.test(row.id())) {
                  refreshes.add(new IdVersion(row.id(), ABSENT));
                } else if (marks.goneAtSource(row)) {
                  gone.add(new IdVersion(row.id(), row.target().orElseThrow()));
                }
              });
    }
    refreshes.flush();
    gone.flush();
    replayDeletesByQuery();
    return progress.toMap();
  }

  private void replaceFromAfter(List<IdVersion> expected) throws IOException {
    Map<String, Long> versions =
        expected.stream().collect(Collectors.toMap(IdVersion::id, IdVersion::version));
    String key = core.getLatestSchema().getUniqueKeyField().getName();
    List<StoredDocuments.Versioned> replacements =
        fetch(List.copyOf(versions.keySet()), spec.after()).stream()
            .map(
                doc ->
                    new StoredDocuments.Versioned(
                        doc, versions.get(doc.getFieldValue(key).toString())))
            .toList();
    progress.fetched.add(replacements.size());
    progress.record(writer.upsertExact(replacements));
  }

  private void deleteGone(List<IdVersion> candidates) throws IOException {
    Set<String> alive = existing(candidates.stream().map(IdVersion::id).toList(), spec.after());
    progress.recordDeletes(
        writer.delete(
            candidates.stream().filter(entry -> !alive.contains(entry.id())).toList(),
            version -> true));
  }

  private void replayDeletesByQuery() throws IOException {
    List<UpdateLog.DBQ> newer = deletesByQuerySinceMark();
    if (newer.isEmpty()) {
      return;
    }
    UpdateLog updateLog = core.getUpdateHandler().getUpdateLog();
    updateLog.openRealtimeSearcher();
    for (UpdateLog.DBQ dbq : newer) {
      ScopeSpec matches =
          new ScopeSpec(
              dbq.q,
              List.of(CommonParams.VERSION_FIELD + ":{" + dbq.version + " TO *]"),
              Optional.empty(),
              Optional.empty(),
              spec.request().now());
      Batch<IdVersion> owned = new Batch<>(spec.request().batchSize(), this::deleteOwned);
      try (CopyLedger.Reader copied = CopyLedger.open(core, spec.job());
          TargetIds target = TargetIds.realtime(core, matches)) {
        Iterator<IdVersion> none = List.<IdVersion>of().iterator();
        Reconcile.join(target.iterator(io), none, List.<IdVersion>of().iterator(), copied)
            .filter(row -> row.target().isPresent() && row.copied().equals(row.target()))
            .forEach(row -> owned.add(new IdVersion(row.id(), row.target().orElseThrow())));
      }
      owned.flush();
    }
  }

  private void deleteOwned(List<IdVersion> owned) throws IOException {
    progress.recordDeletes(writer.delete(owned, version -> true));
  }

  private List<UpdateLog.DBQ> deletesByQuerySinceMark() {
    UpdateLog updateLog = core.getUpdateHandler().getUpdateLog();
    long mark = spec.marks().copy();
    List<UpdateLog.DBQ> newer = Optional.ofNullable(updateLog.getDBQNewer(mark)).orElse(List.of());
    List<UpdateLog.DBQ> retained = Optional.ofNullable(updateLog.getDBQNewer(0)).orElse(List.of());
    boolean historyComplete =
        core.getStartTimeStamp().toInstant().toEpochMilli() < (mark >>> 20)
            && (retained.size() < DELETES_BY_QUERY_KEPT || retained.size() > newer.size());
    if (!newer.isEmpty() && !historyComplete) {
      throw new SolrException(
          ErrorCode.SERVER_ERROR,
          core.getName()
              + " no longer remembers every delete-by-query issued since the copy"
              + " began; rerun the job");
    }
    return newer;
  }

  private Map<String, Object> verify() throws IOException {
    Reconcile.Marks marks = spec.marks();
    Predicate<String> deletedSinceMark = deletedSinceMark();
    try (CopyLedger.Reader copied = spec.inPlace() ? null : CopyLedger.open(core, spec.job())) {
      return findings(
          ids(spec.after()),
          copied == null ? List.<IdVersion>of().iterator() : copied,
          marks::goneAtSource,
          row -> marks.missing(row) && !deletedSinceMark.test(row.id()),
          spec.after());
    } finally {
      if (!spec.inPlace()) {
        CopyLedger.discard(core, spec.job());
      }
    }
  }

  private Map<String, Object> diff() throws IOException {
    Reconcile.DiffMarks marks = new Reconcile.DiffMarks(spec.marks().copy());
    return findings(
        List.<IdVersion>of().iterator(),
        List.<IdVersion>of().iterator(),
        marks::extra,
        marks::missing,
        spec.before());
  }

  private Map<String, Object> findings(
      Iterator<IdVersion> after,
      Iterator<IdVersion> copied,
      Predicate<Reconcile.Row> extraRow,
      Predicate<Reconcile.Row> missingRow,
      Map<String, SnapshotRef> authority)
      throws IOException {
    List<String> suspects = new ArrayList<>();
    Findings missing = new Findings();
    Findings extra = new Findings();
    Batch<String> missingCandidates =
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
    Batch<String> extraCandidates =
        new Batch<>(
            ID_PAGE,
            batch -> {
              Set<String> alive = existing(batch, authority);
              batch.stream().filter(id -> !alive.contains(id)).forEach(extra::add);
            });
    try (TargetIds target = TargetIds.committed(core, targetScope())) {
      Reconcile.join(target.iterator(io), ids(spec.before()), after, copied)
          .forEach(
              row -> {
                cancellation.throwIfCancelled();
                progress.compared.increment();
                if (extraRow.test(row)) {
                  extraCandidates.add(row.id());
                } else if (missingRow.test(row)) {
                  missingCandidates.add(row.id());
                }
              });
    }
    missingCandidates.flush();
    extraCandidates.flush();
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
    Sleeps.sleep(spec.request().settle(), cancellation);
    Predicate<String> deletedSinceMark = deletedSinceMark();
    boolean deletesByQuery = !spec.inPlace() && !deletesByQuerySinceMark().isEmpty();
    List<String> absent =
        suspects.stream()
            .filter(id -> writer.currentVersion(id).filter(version -> version > 0).isEmpty())
            .filter(id -> !deletedSinceMark.test(id))
            .toList();
    if (deletesByQuery) {
      progress.skipped.add(absent.size());
      return List.of();
    }
    Set<String> present = new HashSet<>();
    for (int from = 0; from < absent.size(); from += ID_PAGE) {
      present.addAll(
          existing(absent.subList(from, Math.min(absent.size(), from + ID_PAGE)), authority));
    }
    return absent.stream().filter(present::contains).toList();
  }

  private Predicate<String> deletedSinceMark() {
    Predicate<String> existedAtMark = existedAtBaseline();
    return id ->
        writer
                .currentVersion(id)
                .filter(version -> version < 0 && spec.marks().deletedLive(version))
                .isPresent()
            || existedAtMark.test(id);
  }

  private Predicate<String> existedAtBaseline() {
    if (spec.baseline().isEmpty()) {
      return id -> false;
    }
    String baseline = spec.baseline().get();
    IndexSchema schema = core.getLatestSchema();
    String key = schema.getUniqueKeyField().getName();
    return id -> {
      try {
        return snapshots.use(
            baseline,
            core,
            snapshot ->
                snapshot.searcher().getFirstMatch(new Term(key, schema.indexableUniqueKey(id)))
                    >= 0);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    };
  }

  private ScopeSpec targetScope() {
    return spec.request().scope(Optional.empty(), Optional.empty());
  }

  private Stream<Pipeline.Source<List<StoredDocuments.Versioned>>> pagers(
      SnapshotRef snapshot, ScopeSpec scope) {
    ModifiableSolrParams params = scope.writeTo(params(snapshot));
    params.set(Wire.SLICES, spec.request().slices());
    NamedList<Object> response = source.callSync(snapshot.core(), Command.SOURCE_SCOPE, params);
    progress.expected.add(((Number) response.get(Wire.COUNT)).longValue());
    @SuppressWarnings("unchecked")
    List<List<Number>> slices = (List<List<Number>>) response.get(Wire.SLICES);
    return slices.stream()
        .map(range -> pager(snapshot, scope, range.get(0).intValue(), range.get(1).intValue()));
  }

  private Pipeline.Source<List<StoredDocuments.Versioned>> pager(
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
      List<StoredDocuments.Versioned> documents = versioned(page);
      progress.fetched.add(documents.size());
      return Optional.of(documents);
    };
  }

  private static List<StoredDocuments.Versioned> versioned(NamedList<Object> page) {
    @SuppressWarnings("unchecked")
    List<SolrInputDocument> documents = (List<SolrInputDocument>) page.get(Wire.DOCS);
    @SuppressWarnings("unchecked")
    List<Long> versions = (List<Long>) page.get(Wire.VERSIONS);
    return IntStream.range(0, documents.size())
        .mapToObj(i -> new StoredDocuments.Versioned(documents.get(i), versions.get(i)))
        .toList();
  }

  private static List<SolrInputDocument> documents(List<StoredDocuments.Versioned> page) {
    return page.stream().map(StoredDocuments.Versioned::document).toList();
  }

  private Iterator<IdVersion> ids(Map<String, SnapshotRef> snapshotsBySlice) {
    if (snapshotsBySlice.isEmpty()) {
      return List.<IdVersion>of().iterator();
    }
    return SortedIds.merge(
        spec.parts().stream()
            .map(
                part -> {
                  SnapshotRef snapshot = snapshotsBySlice.get(part.slice());
                  ScopeSpec scope = spec.scope(part);
                  return SortedIds.paged(cursor -> remoteIds(snapshot, scope, cursor), io);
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

  private Set<String> existing(Collection<String> ids, Map<String, SnapshotRef> authority) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    Set<String> found = new HashSet<>();
    relevant(authority).stream()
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

  private List<SolrInputDocument> fetch(List<String> ids, Map<String, SnapshotRef> authority) {
    if (ids.isEmpty()) {
      return List.of();
    }
    List<SolrInputDocument> documents = new ArrayList<>();
    relevant(authority).stream()
        .map(
            snapshot -> {
              ModifiableSolrParams params = params(snapshot);
              ids.forEach(id -> params.add(Wire.IDS, id));
              return source.call(snapshot.core(), Command.SOURCE_FETCH, params);
            })
        .toList()
        .forEach(future -> documents.addAll(documents(versioned(Rpc.join(future)))));
    return documents;
  }

  private List<SnapshotRef> relevant(Map<String, SnapshotRef> bySlice) {
    return spec.parts().stream().map(part -> bySlice.get(part.slice())).distinct().toList();
  }

  private static ModifiableSolrParams params(SnapshotRef snapshot) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.SNAPSHOT, snapshot.id());
    return params;
  }

  private static final class TargetIds implements Closeable {
    private final RefCounted<SolrIndexSearcher> searcher;
    private final Scope scope;

    private TargetIds(SolrCore core, RefCounted<SolrIndexSearcher> searcher, ScopeSpec spec) {
      this.searcher = searcher;
      try (CoreRequest parser = new CoreRequest(core, spec.asQueryParams(), searcher.get())) {
        this.scope =
            parser.call(() -> Scope.compute(searcher.get(), spec, parser, new HashMap<>()));
      } catch (RuntimeException e) {
        searcher.decref();
        throw e;
      }
    }

    static TargetIds committed(SolrCore core, ScopeSpec spec) {
      return new TargetIds(core, core.getSearcher(), spec);
    }

    static TargetIds realtime(SolrCore core, ScopeSpec spec) {
      return new TargetIds(core, core.getRealtimeSearcher(), spec);
    }

    Iterator<IdVersion> iterator(Executor prefetcher) {
      return SortedIds.paged(
          cursor -> {
            try {
              return IdPages.read(searcher.get(), scope::leafBits, cursor, ID_PAGE);
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          },
          prefetcher);
    }

    @Override
    public void close() {
      searcher.decref();
    }
  }

  @FunctionalInterface
  private interface PageWriter {
    CasWriter.Outcome write(List<StoredDocuments.Versioned> page) throws IOException;
  }

  private static final class Batch<T> {
    private final int size;
    private final IoConsumer<List<T>> flusher;
    private List<T> items = new ArrayList<>();

    Batch(int size, IoConsumer<List<T>> flusher) {
      this.size = size;
      this.flusher = flusher;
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
        try {
          flusher.accept(full);
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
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
