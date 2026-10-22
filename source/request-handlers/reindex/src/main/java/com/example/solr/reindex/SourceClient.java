package com.example.solr.reindex;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;

@RequiredArgsConstructor
final class SourceClient {

  private final PhaseSpec spec;
  private final Rpc source;
  private final Executor io;

  record DigestPage(
      List<String> ids, List<Digester.Digest> digests, Set<String> fields, Optional<String> next) {}

  Iterator<IdVersion> ids(Map<String, SnapshotRef> snapshotsBySlice, int pageSize) {
    if (snapshotsBySlice.isEmpty()) {
      return List.<IdVersion>of().iterator();
    }
    return SortedIds.merge(
        spec.parts().stream()
            .map(
                part -> {
                  SnapshotRef snapshot = snapshotsBySlice.get(part.slice());
                  ScopeSpec scope = spec.scope(part);
                  return SortedIds.paged(cursor -> ids(snapshot, scope, cursor, pageSize), io);
                })
            .toList());
  }

  DigestPage digests(SnapshotRef snapshot, ScopeSpec scope, Optional<String> after, int pageSize) {
    ModifiableSolrParams params =
        spec.request().comparison().writeTo(scope.writeTo(params(snapshot)));
    params.set(Wire.MAX, pageSize);
    after.ifPresent(cursor -> params.set(Wire.AFTER, cursor));
    NamedList<Object> response = source.callSync(snapshot.core(), Command.SOURCE_DIGESTS, params);
    @SuppressWarnings("unchecked")
    List<String> ids = (List<String>) response.get(Wire.IDS);
    @SuppressWarnings("unchecked")
    List<Long> hashes = (List<Long>) response.get(Wire.HASHES);
    @SuppressWarnings("unchecked")
    List<Double> newer = (List<Double>) response.get(Wire.NEWER);
    int arity = spec.request().comparison().newer().size();
    List<Digester.Digest> digests =
        IntStream.range(0, ids.size())
            .mapToObj(
                i ->
                    new Digester.Digest(
                        hashes.get(i), newer.subList(i * arity, (i + 1) * arity), 0))
            .toList();
    @SuppressWarnings("unchecked")
    List<String> fields = (List<String>) response.get(Wire.FIELDS);
    return new DigestPage(
        ids, digests, Set.copyOf(fields), Optional.ofNullable((String) response.get(Wire.NEXT)));
  }

  Set<String> existing(Collection<String> ids, Map<String, SnapshotRef> authority) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    Set<String> found = new HashSet<>();
    relevant(authority).stream()
        .map(SnapshotRef::core)
        .distinct()
        .map(
            sourceCore -> {
              ModifiableSolrParams params = new ModifiableSolrParams();
              ids.forEach(id -> params.add(Wire.IDS, id));
              return source.call(sourceCore, Command.SOURCE_EXISTS, params);
            })
        .toList()
        .forEach(
            future -> {
              @SuppressWarnings("unchecked")
              List<String> present = (List<String>) Rpc.join(future).get(Wire.IDS);
              found.addAll(present);
            });
    return found;
  }

  List<SolrInputDocument> fetch(List<String> ids, Map<String, SnapshotRef> authority) {
    if (ids.isEmpty()) {
      return List.of();
    }
    List<SolrInputDocument> documents = new ArrayList<>();
    relevant(authority).stream()
        .map(
            snapshot -> {
              ModifiableSolrParams params = params(snapshot);
              ids.forEach(id -> params.add(Wire.IDS, id));
              return source.call(snapshot.core(), Command.SOURCE_FETCH, params);
            })
        .toList()
        .forEach(future -> documents.addAll(documents(versioned(Rpc.join(future)))));
    return documents;
  }

  static List<StoredDocuments.Versioned> versioned(NamedList<Object> page) {
    @SuppressWarnings("unchecked")
    List<SolrInputDocument> documents = (List<SolrInputDocument>) page.get(Wire.DOCS);
    @SuppressWarnings("unchecked")
    List<Long> versions = (List<Long>) page.get(Wire.VERSIONS);
    return IntStream.range(0, documents.size())
        .mapToObj(i -> new StoredDocuments.Versioned(documents.get(i), versions.get(i)))
        .toList();
  }

  static List<SolrInputDocument> documents(List<StoredDocuments.Versioned> page) {
    return page.stream().map(StoredDocuments.Versioned::document).toList();
  }

  static ModifiableSolrParams params(SnapshotRef snapshot) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.SNAPSHOT, snapshot.id());
    return params;
  }

  private IdPages.Page ids(
      SnapshotRef snapshot, ScopeSpec scope, Optional<String> after, int pageSize) {
    ModifiableSolrParams params = scope.writeTo(params(snapshot));
    params.set(Wire.MAX, pageSize);
    after.ifPresent(cursor -> params.set(Wire.AFTER, cursor));
    NamedList<Object> response = source.callSync(snapshot.core(), Command.SOURCE_IDS, params);
    @SuppressWarnings("unchecked")
    List<List<?>> encoded = (List<List<?>>) response.get(Wire.IDS);
    @SuppressWarnings("unchecked")
    List<IdVersion> page =
        IdVersion.decode((List<String>) encoded.get(0), (List<Long>) encoded.get(1));
    return new IdPages.Page(page, List.of(), Optional.ofNullable((String) response.get(Wire.NEXT)));
  }

  private List<SnapshotRef> relevant(Map<String, SnapshotRef> bySlice) {
    return spec.parts().stream()
        .map(part -> bySlice.get(part.slice()))
        .filter(Objects::nonNull)
        .distinct()
        .toList();
  }
}
