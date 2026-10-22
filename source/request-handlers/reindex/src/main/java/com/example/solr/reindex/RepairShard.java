package com.example.solr.reindex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;
import lombok.RequiredArgsConstructor;
import org.apache.lucene.index.Term;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.core.SolrCore;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.util.RefCounted;

/*
 * Repair walks the source scope in id order and compares, id by id, a digest of the compared
 * stored fields plus the configured "newer" key with the target's copy. Only documents missing on
 * the target, or different and newer at the source, are rewritten through the target chain, each
 * guarded by the target version that was compared, so writes made on the target meanwhile win.
 */
@RequiredArgsConstructor
final class RepairShard {

  private static final int PAGE = 2_000;

  private final SolrCore core;
  private final PhaseSpec spec;
  private final SourceClient sources;
  private final CasWriter writer;
  private final Cancellation cancellation;
  private final Progress progress;
  private final LongAdder missing = new LongAdder();
  private final LongAdder differing = new LongAdder();
  private final LongAdder targetNewer = new LongAdder();
  private final LongAdder identical = new LongAdder();

  Map<String, Object> run() throws IOException {
    for (Plan.SourcePart part : spec.parts()) {
      SnapshotRef snapshot = spec.before().get(part.slice());
      Optional<String> cursor = Optional.empty();
      do {
        cancellation.throwIfCancelled();
        SourceClient.DigestPage page = sources.digests(snapshot, spec.scope(part), cursor, PAGE);
        repair(page, Map.of(part.slice(), snapshot));
        cursor = page.next();
      } while (cursor.isPresent());
    }
    Map<String, Object> result = new LinkedHashMap<>(progress.toMap());
    result.put("absent", missing.sum());
    result.put("differing", differing.sum());
    result.put("targetNewer", targetNewer.sum());
    result.put("identical", identical.sum());
    return result;
  }

  private void repair(SourceClient.DigestPage page, Map<String, SnapshotRef> authority)
      throws IOException {
    Map<String, Digester.Digest> target = targetDigests(page);
    List<IdVersion> stale = new ArrayList<>();
    for (int i = 0; i < page.ids().size(); i++) {
      String id = page.ids().get(i);
      Digester.Digest ours = page.digests().get(i);
      Digester.Digest theirs = target.get(id);
      progress.compared.increment();
      if (theirs == null) {
        missing.increment();
        stale.add(new IdVersion(id, -1));
      } else if (theirs.hash() == ours.hash()) {
        identical.increment();
      } else if (!spec.request().comparison().newer().isEmpty() && ours.compareNewer(theirs) <= 0) {
        targetNewer.increment();
      } else {
        differing.increment();
        stale.add(new IdVersion(id, theirs.version()));
      }
    }
    if (!stale.isEmpty() && !spec.request().dryRun()) {
      write(stale, authority);
    }
  }

  private Map<String, Digester.Digest> targetDigests(SourceClient.DigestPage page) {
    RefCounted<SolrIndexSearcher> searcher = core.getRealtimeSearcher();
    try (CoreRequest request = new CoreRequest(core, new ModifiableSolrParams(), searcher.get())) {
      return request.call(
          () -> {
            IndexSchema schema = searcher.get().getSchema();
            String key = schema.getUniqueKeyField().getName();
            List<String> found = new ArrayList<>();
            List<Integer> docs = new ArrayList<>();
            for (String id : page.ids()) {
              int doc = searcher.get().getFirstMatch(new Term(key, schema.indexableUniqueKey(id)));
              if (doc >= 0) {
                found.add(id);
                docs.add(doc);
              }
            }
            List<Digester.Digest> digests =
                Digester.of(
                        searcher.get(),
                        page.fields()::contains,
                        spec.request().comparison().newer(),
                        request)
                    .digest(docs);
            Map<String, Digester.Digest> byId = new HashMap<>();
            for (int i = 0; i < found.size(); i++) {
              byId.put(found.get(i), digests.get(i));
            }
            return byId;
          });
    } finally {
      searcher.decref();
    }
  }

  private void write(List<IdVersion> stale, Map<String, SnapshotRef> authority) throws IOException {
    Map<String, Long> expected = new HashMap<>();
    stale.forEach(entry -> expected.put(entry.id(), entry.version()));
    String key = core.getLatestSchema().getUniqueKeyField().getName();
    List<SolrInputDocument> documents =
        sources.fetch(stale.stream().map(IdVersion::id).toList(), authority);
    progress.fetched.add(documents.size());
    progress.record(
        writer.upsertExact(
            documents.stream()
                .map(
                    document ->
                        new StoredDocuments.Versioned(
                            document, expected.get(document.getFieldValue(key).toString())))
                .toList()));
  }
}
