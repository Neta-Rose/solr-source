package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.apache.lucene.codecs.CodecUtil;
import org.apache.lucene.index.CodecReader;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.FilterCodecReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.index.SegmentCommitInfo;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.index.SegmentReader;
import org.apache.lucene.misc.store.HardlinkCopyDirectoryWrapper;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.FixedBitSet;
import org.apache.lucene.util.IOUtils;
import org.apache.lucene.util.StringHelper;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.core.DirectoryFactory;
import org.apache.solr.core.SolrCore;
import org.apache.solr.core.StandardDirectoryFactory;
import org.apache.solr.handler.SnapShooter;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.update.SolrIndexWriter;
import org.apache.solr.update.UpdateLog;
import org.apache.solr.util.RefCounted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Mirror populates an empty collection with an identical schema without analysing anything: each
 * target shard leader downloads the source segments its hash range needs, hard-links the ones it
 * mostly keeps (trimming out-of-scope documents by docid), merges only sparse ones, installs the
 * result, and its followers then copy it through Solr's own replica recovery.
 */
final class MirrorShard {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final int CHUNK = 1 << 20;
  private static final Duration MAX_CLOCK_WAIT = Duration.ofMinutes(5);
  private static final String STAGING = "reindex-staging-";
  private static final int MAX_TRANSFERS = 32;
  private static final double LINK_FRACTION = 0.5;

  private final SolrCore core;
  private final PhaseSpec spec;
  private final Rpc source;
  private final Executor io;
  private final Cancellation cancellation;
  private final Progress progress;

  MirrorShard(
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
    if (!(core.getDirectoryFactory() instanceof StandardDirectoryFactory)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "mirror needs a filesystem based directory factory on the target");
    }
  }

  Map<String, Object> run() throws IOException {
    return switch (spec.phase()) {
      case MIRROR_BUILD -> build();
      case MIRROR_INSTALL -> install();
      case MIRROR_ROLLBACK -> rollback();
      case MIRROR_COMMIT -> commit();
      default -> throw new IllegalArgumentException("Not a mirror phase: " + spec.phase());
    };
  }

  private Map<String, Object> build() throws IOException {
    if (documents(false) != 0) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "mirror needs an empty target collection");
    }
    String previous = currentIndexName();
    String buildName = "reindex-build." + timestamp();
    Path dataDir = dataDir();
    Path destination = dataDir.resolve(buildName);
    Map<Plan.SourcePart, Path> stagingDirs =
        spec.parts().stream()
            .collect(
                Collectors.toMap(
                    Function.identity(),
                    part -> dataDir.resolve(STAGING + spec.job() + "-" + part.slice())));
    AtomicBoolean failed = new AtomicBoolean();
    try {
      List<CompletableFuture<Staged>> downloads =
          stagingDirs.entrySet().stream()
              .map(
                  entry ->
                      CompletableFuture.supplyAsync(
                          () -> stage(entry.getKey(), entry.getValue(), failed), io))
              .toList();
      List<Staged> staged = joinAll(downloads, failed);
      long expected = staged.stream().mapToLong(s -> s.manifest().count()).sum();
      assemble(staged, destination);
      IOUtils.fsync(dataDir, true);
      return Map.of("previous", previous, "built", buildName, Wire.COUNT, expected);
    } catch (IOException | RuntimeException e) {
      IOUtils.rm(destination);
      throw e;
    } finally {
      IOUtils.rm(stagingDirs.values().toArray(Path[]::new));
    }
  }

  private Map<String, Object> install() throws IOException {
    PhaseSpec.Built built = spec.mirrorStep().requireBuilt();
    Path dataDir = dataDir();
    Path installed = dataDir.resolve(built.installed());
    if (Files.isDirectory(dataDir.resolve(built.name()))) {
      Files.move(dataDir.resolve(built.name()), installed, StandardCopyOption.ATOMIC_MOVE);
      IOUtils.fsync(dataDir, true);
    }
    String previous = currentIndexName();
    switchTo(built.installed());
    long numDocs = documents(true);
    if (numDocs != built.documents()) {
      switchTo(previous);
      throw new SolrException(
          ErrorCode.SERVER_ERROR,
          "Installed index holds " + numDocs + " documents, expected " + built.documents());
    }
    awaitClock(spec.mirrorStep().clockFloor());
    return Map.of("previous", previous, Wire.COUNT, numDocs);
  }

  private Map<String, Object> rollback() throws IOException {
    PhaseSpec.Built built = spec.mirrorStep().requireBuilt();
    if (!built.previous().equals(currentIndexName())) {
      switchTo(built.previous());
    }
    removeUnlessCurrent(built.installed());
    IOUtils.rm(dataDir().resolve(built.name()));
    return Map.of("index", built.previous());
  }

  private Map<String, Object> commit() {
    PhaseSpec.Built built = spec.mirrorStep().requireBuilt();
    try {
      removeUnlessCurrent(built.previous());
    } catch (IOException | RuntimeException e) {
      log.warn("Could not remove the replaced index {} of {}", built.previous(), core.getName(), e);
    }
    return Map.of("index", currentIndexName());
  }

  private void removeUnlessCurrent(String indexName) throws IOException {
    Path directory = dataDir().resolve(indexName);
    if (!indexName.equals(currentIndexName()) && Files.isDirectory(directory)) {
      core.deleteNonSnapshotIndexFiles(directory.toString());
      IOUtils.rm(directory);
    }
  }

  static void sweep(SolrCore core, Duration olderThan) throws IOException {
    Path dataDir = Path.of(core.getDataDir());
    if (!Files.isDirectory(dataDir)) {
      return;
    }
    Instant cutoff = Instant.now().minus(olderThan);
    List<Path> stale;
    try (Stream<Path> entries = Files.list(dataDir)) {
      stale =
          entries
              .filter(path -> isLeftover(path.getFileName().toString()))
              .filter(path -> modifiedBefore(path, cutoff))
              .toList();
    }
    for (Path path : stale) {
      log.info("Removing leftover reindex directory {}", path);
      IOUtils.rm(path);
    }
  }

  private static boolean isLeftover(String name) {
    return name.startsWith(STAGING) || name.startsWith("reindex-build.");
  }

  private static boolean modifiedBefore(Path path, Instant cutoff) {
    try {
      return Files.getLastModifiedTime(path).toInstant().isBefore(cutoff);
    } catch (IOException e) {
      return false;
    }
  }

  private static <T> List<T> joinAll(List<CompletableFuture<T>> futures, AtomicBoolean failed) {
    List<CompletableFuture<T>> watched =
        futures.stream()
            .map(
                future ->
                    future.whenComplete(
                        (ignored, error) -> {
                          if (error != null) {
                            failed.set(true);
                          }
                        }))
            .toList();
    CompletableFuture<Void> settled =
        CompletableFuture.allOf(
            watched.stream()
                .map(future -> future.handle((value, error) -> value))
                .toArray(CompletableFuture[]::new));
    settled.join();
    return watched.stream().map(Rpc::join).toList();
  }

  private Path dataDir() {
    return Path.of(core.getDataDir());
  }

  private Staged stage(Plan.SourcePart part, Path directory, AtomicBoolean failed) {
    SnapshotRef snapshot = spec.before().get(part.slice());
    try {
      SegmentManifest manifest = manifest(snapshot, spec.scope(part));
      download(snapshot, manifest, directory, failed);
      return new Staged(snapshot, manifest, directory);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private SegmentManifest manifest(SnapshotRef snapshot, ScopeSpec scope) {
    ModifiableSolrParams params = scope.writeTo(new ModifiableSolrParams());
    params.set(Wire.SNAPSHOT, snapshot.id());
    NamedList<Object> response = source.callSync(snapshot.core(), Command.SOURCE_MANIFEST, params);
    return SegmentManifest.fromMap(Rpc.map(response));
  }

  private void download(
      SnapshotRef snapshot, SegmentManifest manifest, Path directory, AtomicBoolean failed)
      throws IOException {
    Files.createDirectories(directory);
    Semaphore permits =
        new Semaphore(
            Math.max(2, Math.min(MAX_TRANSFERS, spec.request().threadsOr(MAX_TRANSFERS / 4))));
    List<CompletableFuture<Void>> files = new ArrayList<>();
    for (Map.Entry<String, Long> file : manifest.files().entrySet()) {
      Path target = Names.resolveIndexFile(directory, file.getKey());
      Files.createFile(target);
      CompletableFuture<?>[] chunks =
          LongStream.iterate(0, offset -> offset < file.getValue(), offset -> offset + CHUNK)
              .mapToObj(
                  offset -> {
                    permits.acquireUninterruptibly();
                    return CompletableFuture.runAsync(
                            () -> fetchChunk(snapshot, file.getKey(), offset, target, failed), io)
                        .whenComplete((ignored, error) -> permits.release());
                  })
              .toArray(CompletableFuture[]::new);
      files.add(
          CompletableFuture.allOf(chunks).thenRunAsync(() -> verify(target, file.getValue()), io));
    }
    joinAll(files, failed);
    try (FSDirectory staged = FSDirectory.open(directory)) {
      staged.sync(manifest.files().keySet());
      staged.syncMetaData();
    }
  }

  private void fetchChunk(
      SnapshotRef snapshot, String file, long offset, Path target, AtomicBoolean failed) {
    try {
      cancellation.throwIfCancelled();
      if (failed.get()) {
        throw new CancellationException("Another transfer of this build failed");
      }
      ModifiableSolrParams params = new ModifiableSolrParams();
      params.set(Wire.SNAPSHOT, snapshot.id());
      params.set(Wire.FILE, file);
      params.set(Wire.OFFSET, Long.toString(offset));
      params.set(Wire.LENGTH, CHUNK);
      byte[] bytes =
          (byte[]) source.callSync(snapshot.core(), Command.SOURCE_FILE, params).get(Wire.BYTES);
      try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE)) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        long position = offset;
        while (buffer.hasRemaining()) {
          position += channel.write(buffer, position);
        }
      }
      progress.bytes.add(bytes.length);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void verify(Path file, long expectedLength) {
    try (FSDirectory directory = FSDirectory.open(file.getParent())) {
      String name = file.getFileName().toString();
      if (directory.fileLength(name) != expectedLength) {
        throw new SolrException(ErrorCode.SERVER_ERROR, "Truncated transfer of " + name);
      }
      try (IndexInput input = directory.openInput(name, IOContext.READONCE)) {
        CodecUtil.checksumEntireFile(input);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void assemble(List<Staged> staged, Path destination) throws IOException {
    IndexWriterConfig config = writerConfig(IndexWriterConfig.OpenMode.CREATE);
    config.setIndexCreatedVersionMajor(createdMajor(staged));
    config.setMergePolicy(new PerReaderMergePolicy(NoMergePolicy.INSTANCE));
    DirectoryFactory factory = core.getDirectoryFactory();
    Directory output =
        factory.get(
            destination.toString(),
            DirectoryFactory.DirContext.DEFAULT,
            core.getSolrConfig().indexConfig.lockType);
    Deque<Closeable> resources = new ArrayDeque<>();
    try (IndexWriter writer = new IndexWriter(new HardlinkCopyDirectoryWrapper(output), config)) {
      Map<String, FixedBitSet> trims = new HashMap<>();
      List<Directory> linked = new ArrayList<>();
      List<CodecReader> merged = new ArrayList<>();
      for (Staged stage : staged) {
        Directory directory = FSDirectory.open(stage.directory());
        resources.push(directory);
        SegmentInfos infos = SegmentInfos.readCommit(directory, stage.manifest().segmentsFile());
        Map<Boolean, List<SegmentCommitInfo>> byLinking =
            infos.asList().stream()
                .filter(info -> stage.selection(info).isPresent())
                .collect(Collectors.partitioningBy(stage::linkable));
        SegmentInfos committed = infos;
        if (!byLinking.get(false).isEmpty()) {
          committed = commitOnly(directory, infos, byLinking.get(false), infos);
          DirectoryReader reader = DirectoryReader.open(directory);
          resources.push(reader);
          merged.addAll(stage.filter(reader));
        }
        if (!byLinking.get(true).isEmpty()) {
          commitOnly(directory, infos, byLinking.get(true), committed);
          linked.add(directory);
          byLinking
              .get(true)
              .forEach(
                  info ->
                      stage
                          .trim(info)
                          .ifPresent(
                              bits -> trims.put(StringHelper.idToString(info.info.getId()), bits)));
        }
      }
      writer.addIndexes(linked.toArray(Directory[]::new));
      writer.addIndexes(merged.toArray(CodecReader[]::new));
      trim(writer, trims);
      writer.setLiveCommitData(commitData().entrySet());
      writer.commit();
    } finally {
      IOUtils.close(resources);
      factory.release(output);
    }
  }

  private static SegmentInfos commitOnly(
      Directory directory,
      SegmentInfos infos,
      List<SegmentCommitInfo> kept,
      SegmentInfos generation)
      throws IOException {
    Set<String> names = kept.stream().map(info -> info.info.name).collect(Collectors.toSet());
    SegmentInfos subset = infos.clone();
    subset.updateGeneration(generation);
    List.copyOf(subset.asList()).stream()
        .filter(info -> !names.contains(info.info.name))
        .forEach(subset::remove);
    subset.commit(directory);
    return subset;
  }

  private static void trim(IndexWriter writer, Map<String, FixedBitSet> trims) throws IOException {
    if (trims.isEmpty()) {
      return;
    }
    try (DirectoryReader reader = DirectoryReader.open(writer)) {
      for (LeafReaderContext leaf : reader.leaves()) {
        FixedBitSet keep =
            trims.get(
                StringHelper.idToString(
                    ((SegmentReader) leaf.reader()).getSegmentInfo().info.getId()));
        Bits live = leaf.reader().getLiveDocs();
        for (int doc = 0; keep != null && doc < leaf.reader().maxDoc(); doc++) {
          if (!keep.get(doc)
              && (live == null || live.get(doc))
              && writer.tryDeleteDocument(reader, leaf.docBase + doc) < 0) {
            throw new SolrException(
                ErrorCode.SERVER_ERROR, "Could not trim a linked segment of " + leaf.reader());
          }
        }
      }
    }
  }

  private static int createdMajor(List<Staged> staged) {
    Set<Integer> majors =
        staged.stream().map(s -> s.snapshot().createdMajor()).collect(Collectors.toSet());
    if (majors.size() != 1) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "Source shards were created by different Lucene versions");
    }
    return majors.iterator().next();
  }

  private IndexWriterConfig writerConfig(IndexWriterConfig.OpenMode mode) throws IOException {
    IndexWriterConfig config = core.getSolrConfig().indexConfig.toIndexWriterConfig(core);
    config.setCodec(core.getCodec());
    config.setOpenMode(mode);
    config.setCommitOnClose(false);
    return config;
  }

  private Map<String, String> commitData() {
    UpdateLog updateLog = core.getUpdateHandler().getUpdateLog();
    long clock = updateLog == null ? 0 : updateLog.getVersionInfo().getNewClock();
    long version = Math.max(clock, spec.mirrorStep().clockFloor() + 1);
    return Map.of(
        SolrIndexWriter.COMMIT_TIME_MSEC_KEY, Long.toString(System.currentTimeMillis()),
        SolrIndexWriter.COMMIT_COMMAND_VERSION, Long.toString(version));
  }

  private void switchTo(String indexName) throws IOException {
    String previous = currentIndexName();
    core.modifyIndexProps(indexName);
    try {
      core.getUpdateHandler().newIndexWriter(false);
      openSearcher();
    } catch (IOException | RuntimeException e) {
      core.modifyIndexProps(previous);
      core.getUpdateHandler().newIndexWriter(false);
      openSearcher();
      throw e;
    }
    UpdateLog updateLog = core.getUpdateHandler().getUpdateLog();
    if (updateLog != null) {
      updateLog.openRealtimeSearcher();
    }
  }

  private void awaitClock(long floor) {
    Instant deadline = Instant.now().plus(MAX_CLOCK_WAIT);
    while ((System.currentTimeMillis() << 20) <= floor) {
      if (Instant.now().isAfter(deadline)) {
        throw new SolrException(
            ErrorCode.SERVER_ERROR,
            "The target clock is too far behind the source versions; check clock synchronisation");
      }
      Sleeps.sleep(Duration.ofMillis(50), cancellation);
    }
  }

  private void openSearcher() {
    @SuppressWarnings("unchecked")
    Future<Void>[] waiter = (Future<Void>[]) new Future<?>[1];
    core.getSearcher(true, false, waiter, true);
    try {
      if (waiter[0] != null) {
        waiter[0].get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SolrException(ErrorCode.SERVER_ERROR, "Interrupted while opening searcher", e);
    } catch (ExecutionException e) {
      throw new SolrException(ErrorCode.SERVER_ERROR, "Failed to open searcher", e.getCause());
    }
  }

  private long documents(boolean liveOnly) {
    RefCounted<SolrIndexSearcher> searcher = core.getSearcher();
    try {
      return liveOnly ? searcher.get().numDocs() : searcher.get().maxDoc();
    } finally {
      searcher.decref();
    }
  }

  private String currentIndexName() {
    return Path.of(core.getNewIndexDir()).getFileName().toString();
  }

  private static String timestamp() {
    return DateTimeFormatter.ofPattern(SnapShooter.DATE_FMT, Locale.ROOT)
        .format(LocalDateTime.now(ZoneId.systemDefault()));
  }

  private record Staged(SnapshotRef snapshot, SegmentManifest manifest, Path directory) {

    Optional<SegmentManifest.SegmentSelection> selection(SegmentCommitInfo info) {
      return manifest.segments().stream()
          .filter(selection -> selection.name().equals(info.info.name))
          .findFirst();
    }

    boolean linkable(SegmentCommitInfo info) {
      SegmentManifest.SegmentSelection selection = selection(info).orElseThrow();
      return selection.keep().isEmpty() || selection.count() >= LINK_FRACTION * info.info.maxDoc();
    }

    Optional<FixedBitSet> trim(SegmentCommitInfo info) {
      return selection(info)
          .filter(selection -> selection.keep().isPresent())
          .map(selection -> selection.keepBits(info.info.maxDoc()));
    }

    List<CodecReader> filter(DirectoryReader reader) {
      Map<String, SegmentManifest.SegmentSelection> byName =
          manifest.segments().stream()
              .collect(
                  Collectors.toMap(SegmentManifest.SegmentSelection::name, Function.identity()));
      return reader.leaves().stream()
          .map(LeafReaderContext::reader)
          .map(CodecReader.class::cast)
          .map(
              leaf -> {
                SegmentManifest.SegmentSelection selection =
                    byName.get(((SegmentReader) leaf).getSegmentInfo().info.name);
                return selection.keep().isEmpty()
                    ? leaf
                    : (CodecReader)
                        new Kept(leaf, selection.keepBits(leaf.maxDoc()), selection.count());
              })
          .toList();
    }
  }

  private static final class Kept extends FilterCodecReader {
    private final Bits live;
    private final int count;

    Kept(CodecReader in, FixedBitSet keep, long count) {
      super(in);
      Bits original = in.getLiveDocs();
      this.live =
          original == null
              ? keep
              : new Bits() {
                @Override
                public boolean get(int index) {
                  return keep.get(index) && original.get(index);
                }

                @Override
                public int length() {
                  return keep.length();
                }
              };
      this.count = Math.toIntExact(count);
    }

    @Override
    public Bits getLiveDocs() {
      return live;
    }

    @Override
    public int numDocs() {
      return count;
    }

    @Override
    public CacheHelper getCoreCacheHelper() {
      return null;
    }

    @Override
    public CacheHelper getReaderCacheHelper() {
      return null;
    }
  }
}
