package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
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
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.FixedBitSet;
import org.apache.lucene.util.IOUtils;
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

final class MirrorShard {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final int CHUNK = 1 << 20;
  private static final Duration MAX_CLOCK_WAIT = Duration.ofMinutes(5);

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
    String indexName = "index." + timestamp();
    Path dataDir = Path.of(core.getDataDir());
    Path destination = dataDir.resolve(indexName);
    List<Staged> staged = new ArrayList<>();
    try {
      List<CompletableFuture<Staged>> downloads =
          spec.parts().stream()
              .map(
                  part ->
                      CompletableFuture.supplyAsync(
                          () ->
                              stage(
                                  part,
                                  dataDir.resolve(
                                      "reindex-staging-" + spec.job() + "-" + part.slice())),
                          io))
              .toList();
      downloads.forEach(download -> staged.add(Rpc.join(download)));
      long expected = staged.stream().mapToLong(s -> s.manifest().count()).sum();
      if (staged.size() == 1 && staged.getFirst().wholeCommit()) {
        Files.move(staged.getFirst().directory(), destination);
        restamp(destination);
      } else {
        merge(staged, destination);
      }
      return Map.of("index", indexName, Wire.COUNT, expected, "previous", previous);
    } catch (IOException | RuntimeException e) {
      IOUtils.rm(destination);
      throw e;
    } finally {
      for (Staged stage : staged) {
        IOUtils.rm(stage.directory());
      }
    }
  }

  private Map<String, Object> install() throws IOException {
    String previous = currentIndexName();
    switchTo(spec.index().orElseThrow());
    long numDocs = documents(true);
    if (numDocs != spec.expected()) {
      switchTo(previous);
      throw new SolrException(
          ErrorCode.SERVER_ERROR,
          "Installed index holds " + numDocs + " documents, expected " + spec.expected());
    }
    awaitClock(spec.clockFloor());
    return Map.of("previous", previous, Wire.COUNT, numDocs);
  }

  private Map<String, Object> rollback() throws IOException {
    String previous = spec.index().orElseThrow();
    String current = currentIndexName();
    if (!previous.equals(current)) {
      switchTo(previous);
      core.deleteNonSnapshotIndexFiles(Path.of(core.getDataDir()).resolve(current).toString());
    }
    return Map.of("index", previous);
  }

  private Map<String, Object> commit() {
    String previous = spec.index().orElseThrow();
    String current = currentIndexName();
    if (!previous.equals(current)) {
      try {
        core.deleteNonSnapshotIndexFiles(Path.of(core.getDataDir()).resolve(previous).toString());
      } catch (IOException | RuntimeException e) {
        log.warn("Could not remove the replaced index {} of {}", previous, core.getName(), e);
      }
    }
    return Map.of("index", current);
  }

  private Staged stage(Plan.SourcePart part, Path directory) {
    SnapshotRef snapshot = spec.before().get(part.slice());
    try {
      SegmentManifest manifest = manifest(snapshot, spec.scope(part));
      download(snapshot, manifest, directory);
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

  private void download(SnapshotRef snapshot, SegmentManifest manifest, Path directory)
      throws IOException {
    Files.createDirectories(directory);
    Semaphore permits = new Semaphore(Math.max(2, Math.min(32, spec.request().threads())));
    List<CompletableFuture<Void>> files = new ArrayList<>();
    for (Map.Entry<String, Long> file : manifest.files().entrySet()) {
      Path target = Names.resolveIndexFile(directory, file.getKey());
      Files.createFile(target);
      CompletableFuture<?>[] chunks =
          LongStream.iterate(0, offset -> offset < file.getValue(), offset -> offset + CHUNK)
              .mapToObj(
                  offset ->
                      CompletableFuture.runAsync(
                          () -> fetchChunk(snapshot, file.getKey(), offset, target, permits), io))
              .toArray(CompletableFuture[]::new);
      files.add(
          CompletableFuture.allOf(chunks).thenRunAsync(() -> verify(target, file.getValue()), io));
    }
    Rpc.join(CompletableFuture.allOf(files.toArray(CompletableFuture[]::new)));
    try (FSDirectory staged = FSDirectory.open(directory)) {
      staged.sync(manifest.files().keySet());
      staged.syncMetaData();
    }
  }

  private void fetchChunk(
      SnapshotRef snapshot, String file, long offset, Path target, Semaphore permits) {
    cancellation.throwIfCancelled();
    permits.acquireUninterruptibly();
    try {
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
    } finally {
      permits.release();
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

  private void restamp(Path destination) throws IOException {
    try (Directory directory = FSDirectory.open(destination);
        IndexWriter writer =
            new IndexWriter(
                directory,
                writerConfig(IndexWriterConfig.OpenMode.APPEND)
                    .setMergePolicy(NoMergePolicy.INSTANCE))) {
      writer.setLiveCommitData(commitData().entrySet());
      writer.commit();
    }
  }

  private void merge(List<Staged> staged, Path destination) throws IOException {
    Set<Integer> majors =
        staged.stream().map(s -> s.snapshot().createdMajor()).collect(Collectors.toSet());
    if (majors.size() != 1) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "Source shards were created by different Lucene versions");
    }
    DirectoryFactory factory = core.getDirectoryFactory();
    Directory output =
        factory.get(
            destination.toString(),
            DirectoryFactory.DirContext.DEFAULT,
            core.getSolrConfig().indexConfig.lockType);
    List<Closeable> resources = new ArrayList<>();
    try {
      List<CodecReader> selected = new ArrayList<>();
      for (Staged stage : staged) {
        Directory directory = FSDirectory.open(stage.directory());
        resources.add(directory);
        DirectoryReader reader = stage.open(directory);
        resources.add(reader);
        selected.addAll(stage.filter(reader));
      }
      IndexWriterConfig config = writerConfig(IndexWriterConfig.OpenMode.CREATE);
      config.setIndexCreatedVersionMajor(majors.iterator().next());
      config.setMergePolicy(new PerReaderMergePolicy(config.getMergePolicy()));
      try (IndexWriter writer = new IndexWriter(output, config)) {
        writer.addIndexes(selected.toArray(CodecReader[]::new));
        writer.setLiveCommitData(commitData().entrySet());
        writer.commit();
      }
    } finally {
      IOUtils.close(resources.reversed());
      factory.release(output);
    }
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
    long version = updateLog == null ? 0 : updateLog.getVersionInfo().getNewClock();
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
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SolrException(ErrorCode.SERVER_ERROR, "Interrupted", e);
      }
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

    boolean wholeCommit() {
      return manifest.wholeCommit(snapshot.segmentCount());
    }

    DirectoryReader open(Directory staged) throws IOException {
      SegmentInfos infos = SegmentInfos.readCommit(staged, manifest.segmentsFile());
      Set<String> wanted =
          manifest.segments().stream()
              .map(SegmentManifest.SegmentSelection::name)
              .collect(Collectors.toSet());
      for (SegmentCommitInfo info : List.copyOf(infos.asList())) {
        if (!wanted.contains(info.info.name)) {
          infos.remove(info);
        }
      }
      infos.commit(staged);
      return DirectoryReader.open(staged);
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
