package com.example.solr.reindex;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.lucene.index.Term;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.util.Version;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.Utils;
import org.apache.solr.core.SolrCore;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.schema.StrField;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.update.UpdateLog;

@RequiredArgsConstructor
final class SourceEndpoint {

  static final int PROTOCOL = 3;
  static final int MAX_PAGE_DOCS = 10_000;
  static final int MAX_PAGE_IDS = 100_000;
  static final int MAX_CHUNK = 4 << 20;

  private final SourceSnapshots snapshots;

  void handle(Command command, SolrCore core, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    switch (command) {
      case SOURCE_DESCRIBE -> describe(core).forEach(rsp::add);
      case SOURCE_PIN -> pin(core, params, rsp);
      case SOURCE_SCOPE -> use(core, params, s -> scope(s, params, rsp));
      case SOURCE_DOCS -> use(core, params, s -> docs(s, params, rsp));
      case SOURCE_IDS -> use(core, params, s -> ids(s, params, rsp));
      case SOURCE_FETCH -> use(core, params, s -> fetch(s, params, rsp));
      case SOURCE_EXISTS -> exists(core, params, rsp);
      case SOURCE_DIGESTS -> use(core, params, s -> digests(core, s, params, rsp));
      case SOURCE_MANIFEST ->
          use(
              core,
              params,
              s -> SegmentManifest.of(s, s.scope(scope(params))).toMap().forEach(rsp::add));
      case SOURCE_FILE -> use(core, params, s -> file(s, params, rsp));
      case SOURCE_RENEW -> use(core, params, s -> rsp.add(Wire.SNAPSHOT, s.id()));
      case SOURCE_RELEASE -> snapshots.release(params.required().get(Wire.SNAPSHOT));
      default -> throw new IllegalArgumentException(command.wireName());
    }
  }

  static Map<String, Object> describe(SolrCore core) {
    IndexSchema schema = core.getLatestSchema();
    return Map.of(
        "protocol",
        PROTOCOL,
        "schemaHash",
        Hashing.sha256(Utils.toJSONString(schema.getNamedPropertyValues())),
        "uniqueKeyIsString",
        schema.getUniqueKeyField().getType() instanceof StrField,
        "luceneMajor",
        Version.LATEST.major,
        "unreadableFields",
        unreadable(schema),
        "versionDocValues",
        Optional.ofNullable(schema.getFieldOrNull(CommonParams.VERSION_FIELD))
            .map(SchemaField::hasDocValues)
            .orElse(false));
  }

  private void pin(SolrCore core, SolrParams params, SolrQueryResponse rsp) throws IOException {
    Duration lease = Duration.ofSeconds(params.getLong(Wire.LEASE, 600));
    if (lease.compareTo(ReindexRequest.MIN_LEASE) < 0
        || lease.compareTo(ReindexRequest.MAX_LEASE) > 0) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Lease out of range: " + lease);
    }
    SourceSnapshot snapshot = snapshots.pin(core, lease);
    SolrIndexSearcher searcher = snapshot.searcher();
    rsp.add(Wire.SNAPSHOT, snapshot.id());
    rsp.add("maxDoc", searcher.maxDoc());
    rsp.add("numDocs", searcher.numDocs());
    rsp.add("maxVersion", snapshot.maxVersion());
    rsp.add("blocks", snapshot.blocks());
    rsp.add("segmentCount", snapshot.commit().getSegmentCount());
    rsp.add("createdMajor", snapshot.createdMajor());
    describe(core).forEach(rsp::add);
  }

  private void scope(SourceSnapshot snapshot, SolrParams params, SolrQueryResponse rsp) {
    Scope scope = snapshot.scope(scope(params));
    rsp.add(Wire.COUNT, scope.count());
    rsp.add(
        Wire.SLICES,
        scope.slices(Math.max(1, Math.min(1024, params.getInt(Wire.SLICES, 1)))).stream()
            .map(range -> List.of(range.from(), range.to()))
            .toList());
  }

  private void docs(SourceSnapshot snapshot, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    Scope scope = snapshot.scope(scope(params));
    int to = Math.min(params.required().getInt(Wire.TO), scope.maxDoc());
    int max = Math.max(1, Math.min(MAX_PAGE_DOCS, params.getInt(Wire.MAX, 1000)));
    int[] docs = new int[max];
    int count = 0;
    int doc =
        scope.nextDoc(Math.max(params.required().getInt(Wire.FROM), params.getInt(Wire.CURSOR, 0)));
    for (; doc < to && count < max; doc = scope.nextDoc(doc + 1)) {
      docs[count++] = doc;
    }
    List<StoredDocuments.Versioned> page =
        new StoredDocuments(snapshot.searcher()).read(Arrays.copyOf(docs, count));
    rsp.add(Wire.DOCS, page.stream().map(StoredDocuments.Versioned::document).toList());
    rsp.add(Wire.VERSIONS, page.stream().map(StoredDocuments.Versioned::version).toList());
    rsp.add(Wire.NEXT, doc < to ? doc : -1);
  }

  private void ids(SourceSnapshot snapshot, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    Scope scope = snapshot.scope(scope(params));
    IdPages.Page page =
        IdPages.read(
            snapshot.searcher(),
            scope::leafBits,
            Optional.ofNullable(params.get(Wire.AFTER)),
            Math.max(1, Math.min(MAX_PAGE_IDS, params.getInt(Wire.MAX, 10_000))));
    rsp.add(Wire.IDS, IdVersion.encode(page.ids()));
    page.next().ifPresent(next -> rsp.add(Wire.NEXT, next));
  }

  private void digests(
      SolrCore core, SourceSnapshot snapshot, SolrParams params, SolrQueryResponse rsp) {
    Scope scope = snapshot.scope(scope(params));
    try (CoreRequest request = new CoreRequest(core, params, snapshot.searcher())) {
      request.call(
          () -> {
            IdPages.Page page =
                IdPages.read(
                    snapshot.searcher(),
                    scope::leafBits,
                    Optional.ofNullable(params.get(Wire.AFTER)),
                    Math.max(1, Math.min(MAX_PAGE_DOCS, params.getInt(Wire.MAX, 1000))));
            Comparison comparison = Comparison.parse(params);
            Digester digester =
                Digester.of(
                    snapshot.searcher(),
                    comparison.comparing(
                        Optional.ofNullable(params.getParams(Wire.SKIPPED))
                            .map(List::of)
                            .orElse(List.of())),
                    comparison.newer(),
                    request);
            List<Digester.Digest> digests = digester.digest(page.docs());
            rsp.add(Wire.FIELDS, List.copyOf(digester.hashedFields()));
            rsp.add(Wire.IDS, page.ids().stream().map(IdVersion::id).toList());
            rsp.add(Wire.HASHES, digests.stream().map(Digester.Digest::hash).toList());
            rsp.add(
                Wire.NEWER, digests.stream().flatMap(digest -> digest.newer().stream()).toList());
            page.next().ifPresent(next -> rsp.add(Wire.NEXT, next));
            return null;
          });
    }
  }

  private void fetch(SourceSnapshot snapshot, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    SolrIndexSearcher searcher = snapshot.searcher();
    IndexSchema schema = searcher.getSchema();
    String key = schema.getUniqueKeyField().getName();
    List<Integer> found = new ArrayList<>();
    for (String id : ids(params)) {
      int doc = searcher.getFirstMatch(new Term(key, schema.indexableUniqueKey(id)));
      if (doc >= 0) {
        found.add(doc);
      }
    }
    int[] docs = found.stream().mapToInt(Integer::intValue).sorted().toArray();
    List<StoredDocuments.Versioned> page = new StoredDocuments(searcher).read(docs);
    rsp.add(Wire.DOCS, page.stream().map(StoredDocuments.Versioned::document).toList());
    rsp.add(Wire.VERSIONS, page.stream().map(StoredDocuments.Versioned::version).toList());
  }

  private void exists(SolrCore core, SolrParams params, SolrQueryResponse rsp) {
    UpdateLog log = core.getUpdateHandler().getUpdateLog();
    if (log == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Source core has no update log");
    }
    IndexSchema schema = core.getLatestSchema();
    rsp.add(
        Wire.IDS,
        ids(params).stream()
            .filter(
                id -> {
                  Long version = log.lookupVersion(schema.indexableUniqueKey(id));
                  return version != null && version > 0;
                })
            .toList());
  }

  private void file(SourceSnapshot snapshot, SolrParams params, SolrQueryResponse rsp)
      throws IOException {
    String name = params.required().get(Wire.FILE);
    if (!snapshot.commit().getFileNames().contains(name)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "File " + name + " is not part of the snapshot");
    }
    long offset = params.required().getLong(Wire.OFFSET);
    int length = Math.max(0, Math.min(params.required().getInt(Wire.LENGTH), MAX_CHUNK));
    rsp.add(
        Wire.BYTES,
        snapshots.transfer(
            pinned -> {
              try (IndexInput input =
                  pinned.commit().getDirectory().openInput(name, IOContext.READONCE)) {
                if (offset < 0 || offset > input.length()) {
                  throw new SolrException(
                      ErrorCode.BAD_REQUEST, "Offset " + offset + " outside " + name);
                }
                byte[] bytes = new byte[(int) Math.min(length, input.length() - offset)];
                input.seek(offset);
                input.readBytes(bytes, 0, bytes.length);
                return bytes;
              }
            },
            snapshot));
  }

  private void use(SolrCore core, SolrParams params, SnapshotAction action) throws IOException {
    snapshots.use(
        params.required().get(Wire.SNAPSHOT),
        core,
        snapshot -> {
          action.run(snapshot);
          return null;
        });
  }

  private static ScopeSpec scope(SolrParams params) {
    return ScopeSpec.readFrom(params);
  }

  private static List<String> ids(SolrParams params) {
    List<String> ids =
        Optional.ofNullable(params.getParams(Wire.IDS)).map(Arrays::asList).orElse(List.of());
    if (ids.size() > MAX_PAGE_IDS) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Too many ids in one request");
    }
    return ids;
  }

  private static List<String> unreadable(IndexSchema schema) {
    return schema.getFields().values().stream()
        .filter(field -> !field.stored())
        .filter(field -> !(field.hasDocValues() && field.useDocValuesAsStored()))
        .filter(field -> !schema.isCopyFieldTarget(field))
        .map(SchemaField::getName)
        .filter(name -> !name.equals(IndexSchema.ROOT_FIELD_NAME))
        .filter(name -> !name.equals(IndexSchema.NEST_PATH_FIELD_NAME))
        .filter(name -> !name.equals(CommonParams.VERSION_FIELD))
        .sorted()
        .toList();
  }

  @FunctionalInterface
  private interface SnapshotAction {
    void run(SourceSnapshot snapshot) throws IOException;
  }
}
