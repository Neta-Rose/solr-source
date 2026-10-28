package com.example.solr.reindex.target;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.client.solrj.request.CoreAdminRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.cloud.Slice;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;

/**
 * Mirror mode: every target shard leader pulls the matching source shard's index files through Solr
 * replication (fetchindex), then its replicas recover from it. Nothing is re-analyzed. Needs the
 * same shard layout on both sides and the source nodes in the target's URL allow-list.
 */
final class Mirror {

  private final Coordinator job;

  Mirror(Coordinator job) {
    this.job = job;
  }

  static boolean sameLayout(DocCollection source, DocCollection target) {
    return ranges(source).equals(ranges(target));
  }

  Map<String, Object> run() {
    DocCollection source = job.sourceCollection();
    DocCollection target = job.targetCollection();
    job.require(
        job.count(job.local(), job.collection(), "*:*", List.of()) == 0,
        "mirror needs an empty target");
    CompletableFuture.allOf(
            target.getActiveSlices().stream()
                .map(slice -> job.async(() -> fetch(slice.getLeader(), leaderFor(source, slice))))
                .toArray(CompletableFuture[]::new))
        .join();
    job.local().call(job.collection(), CollectionAdminRequest.reloadCollection(job.collection()));
    if (job.request().scoped()) {
      UpdateRequest delete = new UpdateRequest();
      delete.deleteByQuery("*:* -(" + scopeQuery() + ")");
      delete.setAction(UpdateRequest.ACTION.COMMIT, true, true);
      job.local().call(job.collection(), delete);
    }
    job.targetCollection().getActiveSlices().stream()
        .flatMap(slice -> slice.getReplicas().stream().filter(r -> !r.equals(slice.getLeader())))
        .filter(replica -> replica.getType() != Replica.Type.PULL)
        .forEach(this::recover);
    job.awaitConsistentReplicas();
    return Map.of("documents", job.count(job.local(), job.collection(), "*:*", List.of()));
  }

  private void fetch(Replica leader, Replica from) {
    NamedList<?> before = replication(leader, "details");
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("command", "fetchindex");
    params.set("leaderUrl", from.getCoreUrl());
    job.credentials()
        .ifPresent(
            c -> {
              params.set("httpBasicAuthUser", c.user());
              params.set("httpBasicAuthPassword", c.password());
            });
    job.local().post(leader, "/replication", params);
    job.poll(
        () -> {
          NamedList<?> now = replication(leader, "details");
          if (times(now, "timesFailed") > times(before, "timesFailed")) {
            throw new SolrException(
                ErrorCode.SERVER_ERROR, "fetchindex failed on " + leader.getCoreName());
          }
          return times(now, "timesIndexReplicated") > times(before, "timesIndexReplicated")
              && "false".equals(follower(now).get("isReplicating"));
        });
  }

  private NamedList<?> replication(Replica replica, String command) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("command", command);
    return job.local().post(replica, "/replication", params);
  }

  private void recover(Replica replica) {
    CoreAdminRequest.RequestRecovery recovery = new CoreAdminRequest.RequestRecovery();
    recovery.setCoreName(replica.getCoreName());
    job.local().call(replica.getBaseUrl(), null, recovery);
  }

  private String scopeQuery() {
    return Stream.concat(Stream.of(job.request().query()), job.request().filters().stream())
        .map(clause -> "+(" + clause + ")")
        .collect(Collectors.joining(" "));
  }

  private static Replica leaderFor(DocCollection source, Slice target) {
    return source.getActiveSlices().stream()
        .filter(slice -> slice.getRange().equals(target.getRange()))
        .map(Slice::getLeader)
        .findFirst()
        .orElseThrow();
  }

  private static List<String> ranges(DocCollection collection) {
    return collection.getActiveSlices().stream()
        .map(slice -> String.valueOf(slice.getRange()))
        .sorted(Comparator.naturalOrder())
        .toList();
  }

  private static NamedList<?> follower(NamedList<?> details) {
    return Optional.ofNullable(
            (NamedList<?>) ((NamedList<?>) details.get("details")).get("follower"))
        .orElseGet(NamedList::new);
  }

  private static int times(NamedList<?> details, String key) {
    return Optional.ofNullable(follower(details).get(key))
        .map(value -> Integer.parseInt(value.toString()))
        .orElse(0);
  }
}
