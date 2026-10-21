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

  private final ConcurrentMap<String, SourceSnapshot> pinned = new ConcurrentHashMap<>();

  SourceSnapshot pin(SolrCore core, Duration lease) throws IOException {
    SourceSnapshot snapshot = SourceSnapshot.pin(UUID.randomUUID().toString(), core, lease);
    pinned.put(snapshot.id(), snapshot);
    return snapshot;
  }

  @SuppressWarnings("ReferenceEquality")
  SourceSnapshot require(String id, SolrCore core) {
    SourceSnapshot snapshot = pinned.get(id);
    if (snapshot == null || snapshot.core() != core) {
      throw new SolrException(
          ErrorCode.CONFLICT, "Snapshot " + id + " is not pinned on core " + core.getName());
    }
    snapshot.touch();
    return snapshot;
  }

  void release(String id) {
    SourceSnapshot snapshot = pinned.remove(id);
    if (snapshot != null) {
      closeQuietly(snapshot);
    }
  }

  void expire() {
    Instant now = Instant.now();
    List<String> expired =
        pinned.values().stream().filter(s -> s.expired(now)).map(SourceSnapshot::id).toList();
    expired.forEach(
        id -> {
          log.warn("Releasing snapshot {} after its lease expired", id);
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

  private static void closeQuietly(SourceSnapshot snapshot) {
    try {
      snapshot.close();
    } catch (IOException | RuntimeException e) {
      log.warn("Failed to release snapshot {}", snapshot.id(), e);
    }
  }
}
