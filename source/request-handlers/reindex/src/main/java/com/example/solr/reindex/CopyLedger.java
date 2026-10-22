package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.stream.Stream;
import org.apache.lucene.codecs.CodecUtil;
import org.apache.lucene.store.BufferedChecksumIndexInput;
import org.apache.lucene.store.ChecksumIndexInput;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.IOUtils;
import org.apache.lucene.util.OfflineSorter;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.core.SolrCore;

final class CopyLedger implements Closeable {

  static final long SEEN = 0;

  private static final String ROOT = "reindex-ledger";
  private static final String UNSORTED = "copy-unsorted";
  private static final String SORTED = "copy";
  private static final int VERSION_BYTES = Long.BYTES;
  private static final Comparator<BytesRef> BY_ID =
      (left, right) ->
          Arrays.compareUnsigned(
              left.bytes,
              left.offset,
              left.offset + left.length - VERSION_BYTES,
              right.bytes,
              right.offset,
              right.offset + right.length - VERSION_BYTES);

  private final Directory directory;
  private final IndexOutput output;
  private final OfflineSorter.ByteSequencesWriter writer;

  private CopyLedger(Directory directory) throws IOException {
    this.directory = directory;
    this.output = directory.createOutput(UNSORTED, IOContext.DEFAULT);
    this.writer = new OfflineSorter.ByteSequencesWriter(output);
  }

  static CopyLedger create(SolrCore core, String job) throws IOException {
    Path location = location(core, job);
    IOUtils.rm(location);
    Files.createDirectories(location);
    return new CopyLedger(FSDirectory.open(location));
  }

  synchronized void record(String id, long version) {
    byte[] key = id.getBytes(StandardCharsets.UTF_8);
    byte[] record = Arrays.copyOf(key, key.length + VERSION_BYTES);
    for (int i = 0; i < VERSION_BYTES; i++) {
      record[key.length + i] = (byte) (version >>> (8 * (VERSION_BYTES - 1 - i)));
    }
    try {
      writer.write(record);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  void seal() throws IOException {
    synchronized (this) {
      CodecUtil.writeFooter(output);
      writer.close();
    }
    String sorted = new OfflineSorter(directory, "sort", BY_ID).sort(UNSORTED);
    directory.rename(sorted, SORTED);
    directory.deleteFile(UNSORTED);
    directory.syncMetaData();
  }

  @Override
  public void close() throws IOException {
    IOUtils.close(writer, directory);
  }

  static Reader open(SolrCore core, String job) throws IOException {
    Directory directory = FSDirectory.open(location(core, job));
    ChecksumIndexInput input = null;
    try {
      input = new BufferedChecksumIndexInput(directory.openInput(SORTED, IOContext.READONCE));
      return new Reader(directory, input);
    } catch (NoSuchFileException e) {
      IOUtils.closeWhileHandlingException(directory);
      throw new SolrException(
          ErrorCode.CONFLICT,
          "No copy ledger for job "
              + job
              + " on "
              + core.getName()
              + "; the shard leader changed since the copy, so the job must be restarted");
    } catch (IOException | RuntimeException e) {
      IOUtils.closeWhileHandlingException(input, directory);
      throw e;
    }
  }

  static void discard(SolrCore core, String job) throws IOException {
    IOUtils.rm(location(core, job));
  }

  static Stream<String> jobs(SolrCore core) throws IOException {
    Path root = Path.of(core.getDataDir()).resolve(ROOT);
    if (!Files.isDirectory(root)) {
      return Stream.empty();
    }
    try (Stream<Path> entries = Files.list(root)) {
      return entries.map(path -> path.getFileName().toString()).toList().stream();
    }
  }

  private static Path location(SolrCore core, String job) {
    return Path.of(core.getDataDir()).resolve(ROOT).resolve(Names.requireToken(job, "job id"));
  }

  static final class Reader implements Closeable, Iterator<IdVersion> {
    private final Directory directory;
    private final ChecksumIndexInput input;
    private final OfflineSorter.ByteSequencesReader records;
    private IdVersion next;

    private Reader(Directory directory, ChecksumIndexInput input) throws IOException {
      this.directory = directory;
      this.input = input;
      this.records = new OfflineSorter.ByteSequencesReader(input, SORTED);
      this.next = read();
    }

    @Override
    public boolean hasNext() {
      return next != null;
    }

    @Override
    public IdVersion next() {
      if (next == null) {
        throw new NoSuchElementException();
      }
      IdVersion current = next;
      next = read();
      return current;
    }

    private IdVersion read() {
      try {
        BytesRef record = records.next();
        if (record == null) {
          CodecUtil.checkFooter(input);
          return null;
        }
        int idLength = record.length - VERSION_BYTES;
        long version = 0;
        for (int i = 0; i < VERSION_BYTES; i++) {
          version = (version << 8) | (record.bytes[record.offset + idLength + i] & 0xFF);
        }
        return new IdVersion(
            new String(record.bytes, record.offset, idLength, StandardCharsets.UTF_8), version);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public void close() throws IOException {
      IOUtils.close(records, directory);
    }
  }
}
