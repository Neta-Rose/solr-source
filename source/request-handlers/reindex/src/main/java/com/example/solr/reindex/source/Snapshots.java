package com.example.solr.reindex.source;

import java.io.Closeable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrQueryRequestBase;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.util.RefCounted;

/**
 * Point-in-time reads of source cores. A pin holds a searcher open; pages run through the core's
 * own /select against it, so cursorMark paging sees one fixed commit. Unused pins expire.
 */
public final class Snapshots implements Closeable {

  private static final int MAX_PINS = 1024;

  private record Pin(
      SolrCore core,
      RefCounted<SolrIndexSearcher> searcher,
      Duration lease,
      AtomicReference<Instant> used) {

    boolean expired(Instant now) {
      return used.get().plus(lease).isBefore(now);
    }
  }

  private final ConcurrentMap<String, Pin> pins = new ConcurrentHashMap<>();

  public Map<String, Object> pin(SolrCore core, Duration lease) {
    if (pins.size() >= MAX_PINS) {
      throw new SolrException(ErrorCode.SERVICE_UNAVAILABLE, "Too many pinned snapshots");
    }
    String id = UUID.randomUUID().toString();
    pins.put(id, new Pin(core, core.getSearcher(), lease, new AtomicReference<>(Instant.now())));
    IndexSchema schema = core.getLatestSchema();
    return Map.of(
        "snapshot",
        id,
        "nested",
        schema.getFieldOrNull(IndexSchema.NEST_PATH_FIELD_NAME) != null,
        "unreadable",
        unreadable(schema));
  }

  public void select(SolrCore core, String id, SolrParams params, SolrQueryResponse rsp) {
    Pin pin = pins.get(id);
    if (pin == null || !pin.core().getName().equals(core.getName())) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Unknown or expired snapshot " + id);
    }
    pin.used().set(Instant.now());
    RefCounted<SolrIndexSearcher> searcher = pin.searcher();
    searcher.incref();
    SolrQueryRequest req =
        new SolrQueryRequestBase(core, params) {
          @Override
          public SolrIndexSearcher getSearcher() {
            return searcher.get();
          }
        };
    SolrRequestInfo.setRequestInfo(new SolrRequestInfo(req, rsp));
    try {
      core.getRequestHandler("/select").handleRequest(req, rsp);
    } finally {
      SolrRequestInfo.clearRequestInfo();
      req.close();
      searcher.decref();
    }
  }

  public void release(String id) {
    release(id, pins.get(id));
  }

  public void releaseFor(SolrCore core) {
    pins.forEach(
        (id, pin) -> release(id, pin.core().getName().equals(core.getName()) ? pin : null));
  }

  public void expire() {
    Instant now = Instant.now();
    pins.forEach((id, pin) -> release(id, pin.expired(now) ? pin : null));
  }

  @Override
  public void close() {
    pins.forEach(this::release);
  }

  private void release(String id, Pin pin) {
    if (pin != null && pins.remove(id, pin)) {
      pin.searcher().decref();
    }
  }

  private static List<String> unreadable(IndexSchema schema) {
    return schema.getFields().values().stream()
        .filter(field -> field.indexed() && !field.stored() && !field.hasDocValues())
        .map(SchemaField::getName)
        .filter(name -> !name.startsWith("_") && schema.getCopySources(name).isEmpty())
        .sorted()
        .toList();
  }
}
