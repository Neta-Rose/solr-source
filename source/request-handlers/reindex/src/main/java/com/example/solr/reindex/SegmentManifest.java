package com.example.solr.reindex;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.lucene.index.IndexCommit;
import org.apache.lucene.index.IndexFileNames;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.SegmentCommitInfo;
import org.apache.lucene.index.SegmentReader;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.FixedBitSet;

record SegmentManifest(
    String segmentsFile, Map<String, Long> files, List<SegmentSelection> segments, long count) {

  static SegmentManifest of(SourceSnapshot snapshot, Scope scope) throws IOException {
    IndexCommit commit = snapshot.commit();
    Directory directory = commit.getDirectory();
    Set<String> needed = new LinkedHashSet<>();
    needed.add(commit.getSegmentsFileName());
    List<SegmentSelection> selections = new ArrayList<>();
    long total = 0;
    for (LeafReaderContext leaf : snapshot.searcher().getRawReader().leaves()) {
      SegmentCommitInfo info = ((SegmentReader) leaf.reader()).getSegmentInfo();
      needed.add(IndexFileNames.segmentFileName(info.info.name, "", "si"));
      long kept = scope.countIn(leaf.docBase, leaf.docBase + leaf.reader().maxDoc());
      if (kept == 0) {
        continue;
      }
      needed.addAll(info.files());
      boolean whole = kept == leaf.reader().numDocs();
      selections.add(
          new SegmentSelection(
              info.info.name, kept, whole ? Optional.empty() : Optional.of(scope.leafWords(leaf))));
      total += kept;
    }
    Map<String, Long> files = new LinkedHashMap<>();
    for (String name : needed) {
      files.put(name, directory.fileLength(name));
    }
    return new SegmentManifest(commit.getSegmentsFileName(), files, selections, total);
  }

  boolean wholeCommit(int segmentCountInCommit) {
    return segments.size() == segmentCountInCommit
        && segments.stream().allMatch(s -> s.keep().isEmpty());
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("segmentsFile", segmentsFile);
    map.put("fileNames", new ArrayList<>(files.keySet()));
    map.put("fileLengths", new ArrayList<>(files.values()));
    map.put(
        "segments",
        segments.stream()
            .map(
                s -> {
                  Map<String, Object> entry = new LinkedHashMap<>();
                  entry.put("name", s.name());
                  entry.put("count", s.count());
                  s.keep().ifPresent(words -> entry.put("keep", toBytes(words)));
                  return entry;
                })
            .toList());
    map.put(Wire.COUNT, count);
    return map;
  }

  @SuppressWarnings("unchecked")
  static SegmentManifest fromMap(Map<String, Object> map) {
    List<String> names = (List<String>) map.get("fileNames");
    List<Long> lengths = (List<Long>) map.get("fileLengths");
    Map<String, Long> files = new LinkedHashMap<>();
    for (int i = 0; i < names.size(); i++) {
      files.put(names.get(i), lengths.get(i));
    }
    List<SegmentSelection> segments =
        ((Collection<Map<String, Object>>) map.get("segments"))
            .stream()
                .map(
                    entry ->
                        new SegmentSelection(
                            (String) entry.get("name"),
                            ((Number) entry.get("count")).longValue(),
                            Optional.ofNullable((byte[]) entry.get("keep"))
                                .map(SegmentManifest::toWords)))
                .toList();
    return new SegmentManifest(
        (String) map.get("segmentsFile"),
        files,
        segments,
        ((Number) map.get(Wire.COUNT)).longValue());
  }

  private static byte[] toBytes(long[] words) {
    ByteBuffer buffer = ByteBuffer.allocate(words.length * Long.BYTES);
    buffer.asLongBuffer().put(words);
    return buffer.array();
  }

  private static long[] toWords(byte[] bytes) {
    long[] words = new long[bytes.length / Long.BYTES];
    ByteBuffer.wrap(bytes).asLongBuffer().get(words);
    return words;
  }

  record SegmentSelection(String name, long count, Optional<long[]> keep) {

    FixedBitSet keepBits(int maxDoc) {
      return new FixedBitSet(keep.orElseThrow(), maxDoc);
    }
  }
}
