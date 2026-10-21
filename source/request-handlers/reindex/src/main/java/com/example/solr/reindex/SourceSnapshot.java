package com.example.solr.reindex;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexCommit;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.util.FixedBitSet;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.core.IndexDeletionPolicyWrapper;
import org.apache.solr.core.SolrCore;
import org.apache.solr.search.SolrIndexSearcher;

final class SourceSnapshot {

  private static final int MAX_SCOPES = 16;

  private final String id;
  private final SolrCore core;
  private final IndexCommit commit;
  private final SolrIndexSearcher searcher;
  private final long maxVersion;
  private final boolean blocks;
  private final int createdMajor;
  private final Duration lease;
  private final Map<String, Scope> scopes =
      new LinkedHashMap<>(MAX_SCOPES, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Scope> eldest) {
          return size() > MAX_SCOPES;
        }
      };
  private final ConcurrentMap<String, FixedBitSet> ranges = new ConcurrentHashMap<>();
  private final AtomicReference<Instant> touched = new AtomicReference<>(Instant.now());
  private final AtomicInteger references = new AtomicInteger(1);

  private SourceSnapshot(
      String id, SolrCore core, IndexCommit commit, SolrIndexSearcher searcher, Duration lease)
      throws IOException {
    this.id = id;
    this.core = core;
    this.commit = commit;
    this.searcher = searcher;
    this.lease = lease;
    this.maxVersion = maxVersionOf(searcher);
    this.blocks = Scope.hasBlocks(searcher);
    this.createdMajor =
        SegmentInfos.readCommit(commit.getDirectory(), commit.getSegmentsFileName())
            .getIndexCreatedVersionMajor();
  }

  static SourceSnapshot pin(String id, SolrCore core, Duration lease) throws IOException {
    IndexDeletionPolicyWrapper policy = core.getDeletionPolicy();
    IndexCommit commit = policy.getAndSaveLatestCommit();
    if (commit == null) {
      throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, "Core has no commit point to pin");
    }
    try {
      SolrIndexSearcher searcher = open(core, commit, id);
      try {
        return new SourceSnapshot(id, core, commit, searcher, lease);
      } catch (IOException | RuntimeException e) {
        searcher.close();
        throw e;
      }
    } catch (IOException | RuntimeException e) {
      policy.releaseCommitPoint(commit);
      throw e;
    }
  }

  private static SolrIndexSearcher open(SolrCore core, IndexCommit commit, String id)
      throws IOException {
    DirectoryReader reader = DirectoryReader.open(commit);
    try {
      return new SolrIndexSearcher(
          core,
          core.getNewIndexDir(),
          core.getLatestSchema(),
          "reindex-" + id,
          reader,
          true,
          false,
          true,
          core.getDirectoryFactory());
    } catch (IOException | RuntimeException e) {
      reader.close();
      throw e;
    }
  }

  String id() {
    return id;
  }

  SolrCore core() {
    return core;
  }

  IndexCommit commit() {
    return commit;
  }

  SolrIndexSearcher searcher() {
    return searcher;
  }

  long maxVersion() {
    return maxVersion;
  }

  boolean blocks() {
    return blocks;
  }

  int createdMajor() {
    return createdMajor;
  }

  boolean acquire() {
    for (int current = references.get(); current > 0; current = references.get()) {
      if (references.compareAndSet(current, current + 1)) {
        touched.set(Instant.now());
        return true;
      }
    }
    return false;
  }

  void release() throws IOException {
    if (references.decrementAndGet() == 0) {
      try {
        searcher.close();
      } finally {
        core.getDeletionPolicy().releaseCommitPoint(commit);
      }
    }
  }

  boolean expired(Instant now) {
    return touched.get().plus(lease).isBefore(now);
  }

  Scope scope(ScopeSpec spec) {
    String key = spec.key();
    synchronized (scopes) {
      Scope cached = scopes.get(key);
      if (cached != null) {
        return cached;
      }
    }
    Scope computed = computeScope(spec);
    synchronized (scopes) {
      Scope raced = scopes.putIfAbsent(key, computed);
      return raced == null ? computed : raced;
    }
  }

  private Scope computeScope(ScopeSpec spec) {
    try (CoreRequest parser = new CoreRequest(core, spec.asQueryParams(), searcher)) {
      return parser.call(() -> Scope.compute(searcher, spec, parser, ranges));
    }
  }

  private static long maxVersionOf(SolrIndexSearcher searcher) throws IOException {
    long max = 0;
    for (LeafReaderContext leaf : searcher.getIndexReader().leaves()) {
      NumericDocValues versions = leaf.reader().getNumericDocValues(CommonParams.VERSION_FIELD);
      if (versions == null) {
        continue;
      }
      for (int doc = versions.nextDoc();
          doc != DocIdSetIterator.NO_MORE_DOCS;
          doc = versions.nextDoc()) {
        max = Math.max(max, versions.longValue());
      }
    }
    return max;
  }
}
