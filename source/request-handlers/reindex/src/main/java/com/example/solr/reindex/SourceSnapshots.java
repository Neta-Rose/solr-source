package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.core.SolrCore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class SourceSnapshots implements Closeable {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final int MAX_PINNED = 256;

  private final ConcurrentMap<String, SourceSnapshot> pinned = new ConcurrentHashMap<>();

  SourceSnapshot pin(SolrCore core, Duration lease) throws IOException {
    if (pinned.size() >= MAX_PINNED) {
      throw new SolrException(
          ErrorCode.SERVICE_UNAVAILABLE, "Too many pinned reindex snapshots on this node");
    }
    SourceSnapshot snapshot = SourceSnapshot.pin(UUID.randomUUID().toString(), core, lease);
    pinned.put(snapshot.id(), snapshot);
    return snapshot;
  }

  @SuppressWarnings("ReferenceEquality")
  <T> T use(String id, SolrCore core, SnapshotWork<T> work) throws IOException {
    SourceSnapshot snapshot = pinned.get(id);
    if (snapshot == null || snapshot.core() != core || !snapshot.acquire()) {
      throw new SolrException(
          ErrorCode.CONFLICT,
          "Snapshot "
              + id
              + " is not pinned on core "
              + core.getName()
              + " (expired, released, or the core was reloaded)");
    }
    try {
      return work.apply(snapshot);
    } finally {
      snapshot.release();
    }
  }

  void release(String id) {
    SourceSnapshot snapshot = pinned.remove(id);
    if (snapshot != null) {
      releaseQuietly(snapshot);
    }
  }

  void expire() {
    Instant now = Instant.now();
    pinned.values().stream()
        .filter(snapshot -> snapshot.expired(now))
        .map(SourceSnapshot::id)
        .toList()
        .forEach(
            id -> {
              log.warn("Releasing reindex snapshot {} after its lease expired", id);
              release(id);
            });
  }

  @SuppressWarnings("ReferenceEquality")
  void releaseFor(SolrCore core) {
    pinned.values().stream()
        .filter(snapshot -> snapshot.core() == core)
        .map(SourceSnapshot::id)
        .toList()
        .forEach(this::release);
  }

  @Override
  public void close() {
    List.copyOf(pinned.keySet()).forEach(this::release);
  }

  private static void releaseQuietly(SourceSnapshot snapshot) {
    try {
      snapshot.release();
    } catch (IOException | RuntimeException e) {
      log.warn("Failed to release reindex snapshot {}", snapshot.id(), e);
    }
  }

  @FunctionalInterface
  interface SnapshotWork<T> {
    T apply(SourceSnapshot snapshot) throws IOException;
  }
}
