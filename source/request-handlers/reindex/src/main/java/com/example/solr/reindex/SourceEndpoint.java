package com.example.solr.reindex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.lucene.index.Term;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.util.Version;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.Utils;
import org.apache.solr.core.SolrCore;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.StrField;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.update.UpdateLog;

final class SourceEndpoint {

  private static final int MAX_CHUNK = 64 << 20;

  private final SourceSnapshots snapshots;

  SourceEndpoint(SourceSnapshots snapshots) {
    this.snapshots = snapshots;
  }

  void handle(Command command, SolrCore core, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    switch (command) {
      case SOURCE_PIN -> pin(core, params, rsp);
      case SOURCE_SCOPE -> scope(core, params, rsp);
      case SOURCE_DOCS -> docs(core, params, rsp);
      case SOURCE_IDS -> ids(core, params, rsp);
      case SOURCE_FETCH -> fetch(core, params, rsp);
      case SOURCE_EXISTS -> exists(core, params, rsp);
      case SOURCE_MANIFEST -> manifest(core, params, rsp);
      case SOURCE_FILE -> file(core, params, rsp);
      case SOURCE_RELEASE -> snapshots.release(params.required().get(Wire.SNAPSHOT));
      default -> throw new IllegalArgumentException(command.wireName());
    }
  }

  static Map<String, Object> describe(SolrCore core) {
    IndexSchema schema = core.getLatestSchema();
    return Map.of(
        "schemaHash",
        schemaHash(schema),
        "uniqueKey",
        schema.getUniqueKeyField().getName(),
        "uniqueKeyIsString",
        schema.getUniqueKeyField().getType() instanceof StrField,
        "luceneMajor",
        Version.LATEST.major);
  }

  private void pin(SolrCore core, SolrParams params, SolrQueryResponse rsp) throws IOException {
    SourceSnapshot snapshot =
        snapshots.pin(core, Duration.ofSeconds(params.getLong(Wire.LEASE, 600)));
    SolrIndexSearcher searcher = snapshot.searcher();
    rsp.add(Wire.SNAPSHOT, snapshot.id());
    rsp.add("generation", snapshot.commit().getGeneration());
    rsp.add("maxDoc", searcher.maxDoc());
    rsp.add("numDocs", searcher.numDocs());
    rsp.add("maxVersion", snapshot.maxVersion());
    rsp.add("blocks", snapshot.blocks());
    rsp.add("segmentCount", snapshot.commit().getSegmentCount());
    describe(core).forEach(rsp::add);
  }

  private void scope(SolrCore core, SolrParams params, SolrQueryResponse rsp) {
    Scope scope = scopeOf(core, params);
    rsp.add(Wire.COUNT, scope.count());
    rsp.add(
        Wire.SLICES,
        scope.slices(params.getInt(Wire.SLICES, 1)).stream()
            .map(range -> List.of(range.from(), range.to()))
            .toList());
  }

  private void docs(SolrCore core, SolrParams params, SolrQueryResponse rsp) {
    SourceSnapshot snapshot = snapshotOf(core, params);
    Scope scope = snapshot.scope(ScopeSpec.readFrom(params));
    int to = Math.min(params.required().getInt(Wire.TO), scope.maxDoc());
    int max = params.getInt(Wire.MAX, 1000);
    StoredDocuments reader =
        new StoredDocuments(snapshot.searcher().getSchema(), snapshot.searcher().getDocFetcher());
    List<SolrInputDocument> page = new ArrayList<>(max);
    int doc =
        scope.nextDoc(Math.max(params.required().getInt(Wire.FROM), params.getInt(Wire.CURSOR, 0)));
    for (; doc < to && page.size() < max; doc = scope.nextDoc(doc + 1)) {
      page.add(reader.read(doc));
    }
    rsp.add(Wire.DOCS, page);
    rsp.add(Wire.NEXT, doc < to ? doc : -1);
  }

  private void ids(SolrCore core, SolrParams params, SolrQueryResponse rsp) throws IOException {
    SourceSnapshot snapshot = snapshotOf(core, params);
    Scope scope = snapshot.scope(ScopeSpec.readFrom(params));
    IdPages.Page page =
        IdPages.read(
            snapshot.searcher(),
            scope::leafBits,
            Optional.ofNullable(params.get(Wire.AFTER)),
            params.getInt(Wire.MAX, 10_000));
    rsp.add(Wire.IDS, IdVersion.encode(page.ids()));
    page.next().ifPresent(next -> rsp.add(Wire.NEXT, next));
  }

  private void fetch(SolrCore core, SolrParams params, SolrQueryResponse rsp) throws IOException {
    SourceSnapshot snapshot = snapshotOf(core, params);
    SolrIndexSearcher searcher = snapshot.searcher();
    IndexSchema schema = searcher.getSchema();
    StoredDocuments reader = new StoredDocuments(schema, searcher.getDocFetcher());
    String key = schema.getUniqueKeyField().getName();
    List<SolrInputDocument> found = new ArrayList<>();
    for (String id : idsOf(params)) {
      int doc = searcher.getFirstMatch(new Term(key, schema.indexableUniqueKey(id)));
      if (doc >= 0) {
        found.add(reader.read(doc));
      }
    }
    rsp.add(Wire.DOCS, found);
  }

  private void exists(SolrCore core, SolrParams params, SolrQueryResponse rsp) {
    UpdateLog log = core.getUpdateHandler().getUpdateLog();
    if (log == null) {
      throw new SolrException(ErrorCode.SERVER_ERROR, "Source core has no update log");
    }
    IndexSchema schema = core.getLatestSchema();
    rsp.add(
        Wire.IDS,
        idsOf(params).stream()
            .filter(
                id -> {
                  Long version = log.lookupVersion(schema.indexableUniqueKey(id));
                  return version != null && version > 0;
                })
            .toList());
  }

  private void manifest(SolrCore core, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    SourceSnapshot snapshot = snapshotOf(core, params);
    SegmentManifest.of(snapshot, snapshot.scope(ScopeSpec.readFrom(params)))
        .toMap()
        .forEach(rsp::add);
  }

  private void file(SolrCore core, SolrParams params, SolrQueryResponse rsp) throws IOException {
    SourceSnapshot snapshot = snapshotOf(core, params);
    String name = params.required().get(Wire.FILE);
    if (!snapshot.commit().getFileNames().contains(name)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "File " + name + " is not part of the snapshot");
    }
    long offset = params.required().getLong(Wire.OFFSET);
    int length = Math.min(params.required().getInt(Wire.LENGTH), MAX_CHUNK);
    try (IndexInput input = snapshot.commit().getDirectory().openInput(name, IOContext.READONCE)) {
      int available = (int) Math.max(0, Math.min(length, input.length() - offset));
      byte[] bytes = new byte[available];
      input.seek(offset);
      input.readBytes(bytes, 0, available);
      rsp.add(Wire.BYTES, bytes);
    }
  }

  private SourceSnapshot snapshotOf(SolrCore core, SolrParams params) {
    return snapshots.require(params.required().get(Wire.SNAPSHOT), core);
  }

  private Scope scopeOf(SolrCore core, SolrParams params) {
    return snapshotOf(core, params).scope(ScopeSpec.readFrom(params));
  }

  private static List<String> idsOf(SolrParams params) {
    return Optional.ofNullable(params.getParams(Wire.IDS)).map(Arrays::asList).orElse(List.of());
  }

  private static String schemaHash(IndexSchema schema) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(
                      Utils.toJSONString(schema.getNamedPropertyValues())
                          .getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
