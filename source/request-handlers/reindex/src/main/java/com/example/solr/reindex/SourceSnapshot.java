package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexCommit;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.core.IndexDeletionPolicyWrapper;
import org.apache.solr.core.SolrCore;
import org.apache.solr.search.SolrIndexSearcher;

final class SourceSnapshot implements Closeable {

  private final String id;
  private final SolrCore core;
  private final IndexCommit commit;
  private final SolrIndexSearcher searcher;
  private final long maxVersion;
  private final boolean blocks;
  private final Duration lease;
  private final ConcurrentMap<String, Scope> scopes = new ConcurrentHashMap<>();
  private final AtomicReference<Instant> touched = new AtomicReference<>(Instant.now());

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
  }

  static SourceSnapshot pin(String id, SolrCore core, Duration lease) throws IOException {
    IndexDeletionPolicyWrapper policy = core.getDeletionPolicy();
    IndexCommit commit = policy.getAndSaveLatestCommit();
    if (commit == null) {
      throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, "Core has no commit point to pin");
    }
    try {
      SolrIndexSearcher searcher =
          new SolrIndexSearcher(
              core,
              core.getNewIndexDir(),
              core.getLatestSchema(),
              "reindex-" + id,
              DirectoryReader.open(commit),
              true,
              false,
              true,
              core.getDirectoryFactory());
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

  void touch() {
    touched.set(Instant.now());
  }

  boolean expired(Instant now) {
    return touched.get().plus(lease).isBefore(now);
  }

  Scope scope(ScopeSpec spec) {
    return scopes.computeIfAbsent(spec.key(), key -> computeScope(spec));
  }

  private Scope computeScope(ScopeSpec spec) {
    try (CoreRequest parser = new CoreRequest(core, spec.asQueryParams())) {
      return Scope.compute(searcher, spec, parser);
    } catch (IOException e) {
      throw new SolrException(ErrorCode.SERVER_ERROR, "Failed to compute scope", e);
    }
  }

  @Override
  public void close() throws IOException {
    try {
      searcher.close();
    } finally {
      core.getDeletionPolicy().releaseCommitPoint(commit);
    }
  }

  private static long maxVersionOf(SolrIndexSearcher searcher) throws IOException {
    long max = 0;
    for (LeafReaderContext leaf : searcher.getRawReader().leaves()) {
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
