package com.example.solr.reindex;

import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.ClusterState;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.cloud.Slice;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class Orchestrator implements Runnable {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final Duration POLL = Duration.ofMillis(500);
  private static final Duration SAVE_INTERVAL = Duration.ofSeconds(5);
  private static final Duration BEST_EFFORT_WAIT = Duration.ofSeconds(30);
  private static final int MAX_POLL_FAILURES = 20;
  private static final Duration REPLICA_WAIT = Duration.ofMinutes(30);
  private static final String RECOVERING = "_recovering";
  private static final String SUCCEEDED = "succeeded";
  private static final String FAILED = "failed";

  private final JobRecord record;
  private final NodeServices services;
  private final JobStore store;
  private final Rpc target;
  private final Rpc source;
  private final Supplier<ClusterState> targetState;
  private final Supplier<ClusterState> sourceState;
  private final boolean inPlace;
  private final List<Pinned> pinned = new CopyOnWriteArrayList<>();
  private volatile Optional<Map<String, Object>> abandoned = Optional.empty();
  private volatile Plan plan;
  private volatile Instant lastSave = Instant.EPOCH;
  private volatile Instant lastRenewal = Instant.now();
  private volatile CompletableFuture<Void> renewals = CompletableFuture.completedFuture(null);

  Orchestrator(JobRecord record, NodeServices services, String handler) {
    this.record = record;
    this.services = services;
    this.store = services.jobStore();
    this.target = services.local(handler);
    this.source = services.source(record.request().source());
    this.targetState = services.localState();
    this.sourceState = services.sourceState(record.request().source());
    this.inPlace = record.request().inPlace(record.collection());
  }

  void preflight() {
    Plan current = plan();
    Map<String, Object> sourceInfo = describe(source, current.sources().values().iterator().next());
    requireProtocol(sourceInfo, "source");
    require(
        Boolean.TRUE.equals(sourceInfo.get("uniqueKeyIsString")),
        "The source uniqueKey must be a string field");
    require(
        Boolean.TRUE.equals(sourceInfo.get("versionDocValues")),
        "The source _version_ field needs docValues");
    if (request().mode() == Mode.MIRROR) {
      Map<String, Object> targetInfo = describe(target, current.targets().get(0).leader());
      require(
          Objects.equals(sourceInfo.get("luceneMajor"), targetInfo.get("luceneMajor")),
          "mirror needs the same Lucene major version on source and target; use mode=reprocess");
      require(
          Objects.equals(sourceInfo.get("schemaHash"), targetInfo.get("schemaHash")),
          "mirror needs identical schemas on source and target");
      DocCollection collection = targetState.get().getCollection(record.collection());
      Set<String> live = targetState.get().getLiveNodes();
      require(
          replicasOf(collection).allMatch(replica -> replica.isActive(live)),
          "mirror needs every target replica to be active");
    } else if (!request().allowLossy()
        && sourceInfo.get("unreadableFields") instanceof List<?> lost
        && !lost.isEmpty()) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          "Source fields "
              + lost
              + " are neither stored nor docValues-as-stored and would be"
              + " lost; set allowLossy=true to reindex anyway");
    }
  }

  void recoverFrom(Optional<Map<String, Object>> previous) {
    abandoned =
        previous
            .filter(map -> !JobRecord.State.RUNNING.name().equals(map.get(Wire.STATE)))
            .filter(
                map ->
                    Boolean.TRUE.equals(map.get(JobRecord.READ_ONLY_HELD))
                        || !JobRecord.dropped(map).isEmpty());
    abandoned.ifPresent(
        map -> {
          record.holdReadOnly(Boolean.TRUE.equals(map.get(JobRecord.READ_ONLY_HELD)));
          record.installs(JobRecord.installs(map));
          record.dropped(JobRecord.dropped(map));
        });
  }

  @Override
  public void run() {
    log.info(
        "Reindex job {} started on {}: {}", record.id(), record.collection(), request().toMap());
    try {
      abandoned.ifPresent(this::recover);
      Map<String, Object> result =
          switch (request().mode()) {
            case MIRROR -> mirror();
            case REPROCESS -> reprocess();
            case REPAIR -> repair();
          };
      long missing = total(result, "missing");
      long extra = total(result, "extra");
      if (missing + extra == 0 || request().dryRun()) {
        finish(JobRecord.State.SUCCEEDED, result, null);
      } else {
        finish(
            JobRecord.State.FAILED,
            result,
            "Verification found " + missing + " missing and " + extra + " unexpected documents");
      }
    } catch (CancellationException e) {
      finish(JobRecord.State.ABORTED, Map.of(), e.getMessage());
    } catch (RuntimeException | Error e) {
      log.error("Reindex job {} failed", record.id(), e);
      finish(JobRecord.State.FAILED, Map.of(), Failures.describe(e));
    } finally {
      release();
      discardLedgers();
      store.release(record.collection(), record.id());
    }
  }

  private void discardLedgers() {
    Plan current = plan;
    if (request().mode() == Mode.REPROCESS && !inPlace && current != null) {
      abortTargets(current.targets().stream().map(Plan.TargetShard::leader).toList());
    }
  }

  private void recover(Map<String, Object> previous) {
    log.warn(
        "Recovering {} from lost job {} that held it read-only",
        record.collection(),
        previous.get("id"));
    record.phase("recover");
    List<Assignment> rollbacks = rollbacksOf(JobRecord.installs(previous));
    if (!rollbacks.isEmpty()) {
      Round round = round("recover-rollback", rollbacks, false);
      if (!round.allSucceeded()) {
        throw new SolrException(
            ErrorCode.SERVER_ERROR,
            "Could not roll back replicas left by lost job "
                + previous.get("id")
                + ": "
                + round.failures()
                + "; the collection stays read-only until they are repaired");
      }
    }
    restoreFollowers();
    if (record.readOnlyHeld()) {
      setReadOnly(false);
    }
    record.installs(List.of());
    record.holdReadOnly(false);
    save(true);
  }

  private Map<String, Object> reprocess() {
    Plan current = plan();
    if (inPlace) {
      commitSource();
      Map<String, SnapshotRef> before = pin(current);
      checkRouting(current, before);
      if (request().dryRun()) {
        return summarize(
            fanOut("diff", leaders(current, PhaseSpec.Phase.DIFF, before, Map.of(), Map.of())));
      }
      fanOut("copy", leaders(current, PhaseSpec.Phase.COPY, before, Map.of(), Map.of()));
      commitTarget();
      Map<String, Object> verified =
          summarize(
              fanOut("verify", leaders(current, PhaseSpec.Phase.VERIFY, before, before, Map.of())));
      awaitHealthyReplicas();
      return verified;
    }
    Map<String, Mark> marks = marks(current);
    commitSource();
    Map<String, SnapshotRef> before = pin(current);
    checkRouting(current, before);
    if (request().dryRun()) {
      return summarize(
          fanOut("diff", leaders(current, PhaseSpec.Phase.DIFF, before, Map.of(), marks)));
    }
    Map<String, Object> verified =
        withoutFollowers(
            request().rebuildReplicas() && marks.values().stream().allMatch(Mark::empty),
            () -> {
              fanOut("copy", leaders(current, PhaseSpec.Phase.COPY, before, Map.of(), marks));
              settle();
              commitSource();
              Map<String, SnapshotRef> after = pin(current);
              commitTarget();
              fanOut("converge", leaders(current, PhaseSpec.Phase.CONVERGE, before, after, marks));
              commitTarget();
              return summarize(
                  fanOut("verify", leaders(current, PhaseSpec.Phase.VERIFY, before, after, marks)));
            });
    awaitHealthyReplicas();
    return verified;
  }

  private Map<String, Object> repair() {
    Plan current = plan();
    commitSource();
    Map<String, SnapshotRef> before = pin(current);
    checkRouting(current, before);
    Map<String, Object> result =
        summarize(
            fanOut("repair", leaders(current, PhaseSpec.Phase.REPAIR, before, Map.of(), Map.of())));
    if (!request().dryRun()) {
      commitTarget();
      awaitHealthyReplicas();
    }
    return result;
  }

  @SuppressWarnings("try")
  private <T> T withoutFollowers(boolean drop, Supplier<T> work) {
    try (Restoring restoring = this::restoreFollowers) {
      if (drop) {
        dropFollowers();
      }
      return work.get();
    }
  }

  @FunctionalInterface
  private interface Restoring extends AutoCloseable {
    @Override
    void close();
  }

  private void dropFollowers() {
    record.phase("drop-followers");
    followers()
        .toList()
        .forEach(
            follower -> {
              record.dropped(
                  Stream.concat(
                          record.dropped().stream(),
                          Stream.of(
                              Map.<String, Object>of(
                                  "shard", follower.getShard(),
                                  "node", follower.getNodeName(),
                                  "type", follower.getType().name(),
                                  "replica", follower.getName())))
                      .toList());
              save(true);
              admin(
                  CollectionAdminRequest.deleteReplica(
                      record.collection(), follower.getShard(), follower.getName()));
            });
  }

  private void restoreFollowers() {
    if (record.dropped().isEmpty()) {
      return;
    }
    record.phase("restore-followers");
    for (Map<String, Object> follower : record.dropped()) {
      String shard = (String) follower.get("shard");
      if (targetState
              .get()
              .getCollection(record.collection())
              .getSlice(shard)
              .getReplica((String) follower.get("replica"))
          == null) {
        admin(
            CollectionAdminRequest.addReplicaToShard(
                    record.collection(), shard, Replica.Type.valueOf((String) follower.get("type")))
                .setNode((String) follower.get("node")));
      }
      record.dropped(record.dropped().stream().filter(entry -> !entry.equals(follower)).toList());
      save(true);
    }
  }

  private void resyncFollowers(List<Assignment> installs) {
    record.phase("resync");
    DocCollection collection = targetState.get().getCollection(record.collection());
    installs.forEach(
        install -> {
          Slice slice = collection.getSlice(install.shard());
          Replica leader = slice.getLeader();
          if (leader == null || !leader.getCoreName().equals(install.core().core())) {
            throw new SolrException(
                ErrorCode.SERVICE_UNAVAILABLE,
                "Leadership of "
                    + install.shard()
                    + " moved away from the core holding the mirror");
          }
          services.resync(
              record.collection(),
              slice.getName(),
              leader.getName(),
              slice.getReplicas().stream()
                  .filter(replica -> !replica.equals(leader))
                  .filter(replica -> replica.getType() != Replica.Type.PULL)
                  .map(Replica::getName)
                  .collect(Collectors.toSet()));
        });
  }

  private Stream<Replica> followers() {
    return targetState.get().getCollection(record.collection()).getActiveSlices().stream()
        .flatMap(
            slice ->
                slice.getReplicas().stream().filter(replica -> !replica.equals(slice.getLeader())));
  }

  private void awaitHealthyReplicas() {
    record.phase("replicas");
    save(true);
    Instant deadline = Instant.now().plus(REPLICA_WAIT);
    while (true) {
      List<String> lagging = laggingReplicas();
      if (lagging.isEmpty()) {
        return;
      }
      if (Instant.now().isAfter(deadline)) {
        throw new SolrException(
            ErrorCode.SERVER_ERROR,
            "Target replicas "
                + lagging
                + " did not catch up with their leaders within "
                + REPLICA_WAIT.toMinutes()
                + " minutes");
      }
      unwanted()
          .ifPresent(
              e -> {
                throw e;
              });
      renewSnapshots();
      Sleeps.sleep(POLL);
    }
  }

  private List<String> laggingReplicas() {
    ClusterState state = targetState.get();
    Set<String> live = state.getLiveNodes();
    List<String> lagging = new ArrayList<>();
    state
        .getCollection(record.collection())
        .getActiveSlices()
        .forEach(
            slice -> {
              Map<String, Long> terms = store.shardTerms(record.collection(), slice.getName());
              long highest =
                  terms.entrySet().stream()
                      .filter(e -> !e.getKey().endsWith(RECOVERING))
                      .mapToLong(Map.Entry::getValue)
                      .max()
                      .orElse(0);
              slice.getReplicas().stream()
                  .filter(
                      replica ->
                          !replica.isActive(live)
                              || terms.containsKey(replica.getName() + RECOVERING)
                              || terms.getOrDefault(replica.getName(), highest) < highest)
                  .forEach(replica -> lagging.add(replica.getCoreName()));
            });
    return lagging;
  }

  private Map<String, Object> mirror() {
    Plan current = plan();
    record.holdReadOnly(true);
    save(true);
    boolean writable = true;
    try {
      setReadOnly(true);
      commitSource();
      Map<String, SnapshotRef> snapshots = pin(current);
      long clockFloor =
          snapshots.values().stream().mapToLong(SnapshotRef::maxVersion).max().orElse(0);
      List<Assignment> builds = builders(current, snapshots, clockFloor);
      Round built = round("build", builds, true);
      List<Assignment> installs =
          built.succeeded().entrySet().stream()
              .map(e -> e.getKey().installing(e.getValue()))
              .toList();
      if (!built.allSucceeded()) {
        discard(installs);
        throw built.failure();
      }
      record.installs(installs.stream().map(Assignment::toMap).toList());
      save(true);
      Round installed = round("install", installs, true);
      if (!installed.allSucceeded()) {
        writable = discard(installs);
        throw installed.failure();
      }
      record.installs(List.of());
      save(true);
      Round cleanup = round("cleanup", phase(installs, PhaseSpec.Phase.MIRROR_COMMIT), false);
      if (!cleanup.allSucceeded()) {
        log.warn(
            "Reindex job {} could not remove replaced indexes: {}",
            record.id(),
            cleanup.failures());
      }
      restoreWrites();
      writable = false;
      resyncFollowers(installs);
      awaitHealthyReplicas();
      return summarize(installed.succeeded());
    } finally {
      if (writable) {
        restoreWrites();
      }
    }
  }

  private boolean discard(List<Assignment> installs) {
    Round rollback = round("rollback", phase(installs, PhaseSpec.Phase.MIRROR_ROLLBACK), false);
    if (rollback.allSucceeded()) {
      record.installs(List.of());
      save(true);
      return true;
    }
    log.error(
        "Reindex job {} could not roll back {}; {} stays read-only",
        record.id(),
        rollback.failures(),
        record.collection());
    return false;
  }

  private void restoreWrites() {
    try {
      if (store.ownedBy(record.collection(), record.id())) {
        setReadOnly(false);
        record.holdReadOnly(false);
        save(true);
      }
    } catch (RuntimeException e) {
      log.error(
          "Reindex job {} could not make {} writable again", record.id(), record.collection(), e);
    }
  }

  private Plan plan() {
    Plan current = plan;
    if (current == null) {
      current =
          Plan.of(
              sourceState.get(),
              request().source().collection(),
              targetState.get(),
              record.collection());
      plan = current;
    }
    return current;
  }

  private Map<String, Mark> marks(Plan current) {
    Round round =
        round("mark", leaders(current, PhaseSpec.Phase.MARK, Map.of(), Map.of(), Map.of()), true);
    Map<String, Mark> marks = new LinkedHashMap<>();
    round
        .succeeded()
        .forEach(
            (assignment, result) -> {
              Mark mark =
                  new Mark(
                      ((Number) result.get("mark")).longValue(),
                      (String) result.get("baseline"),
                      ((Number) result.getOrDefault("documents", 1)).longValue() == 0);
              pinned.add(new Pinned(target, assignment.core(), mark.baseline()));
              marks.put(assignment.shard(), mark);
            });
    if (!round.allSucceeded()) {
      throw round.failure();
    }
    return marks;
  }

  private Map<String, SnapshotRef> pin(Plan current) {
    record.phase("snapshot");
    save(true);
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.LEASE, Long.toString(request().lease().toSeconds()));
    Map<String, CompletableFuture<SnapshotRef>> calls = new LinkedHashMap<>();
    current
        .sources()
        .forEach(
            (slice, core) ->
                calls.put(
                    slice,
                    source
                        .call(core, Command.SOURCE_PIN, params)
                        .thenApply(
                            response -> {
                              SnapshotRef snapshot = SnapshotRef.of(core, response);
                              pinned.add(new Pinned(source, core, snapshot.id()));
                              return snapshot;
                            })));
    settled(calls.values().stream());
    Map<String, SnapshotRef> snapshots = new LinkedHashMap<>();
    calls.forEach((slice, call) -> snapshots.put(slice, Rpc.join(call)));
    if (request().mode() != Mode.MIRROR
        && snapshots.values().stream().anyMatch(SnapshotRef::blocks)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          request().mode().wireName() + " does not support nested documents; use mirror");
    }
    return snapshots;
  }

  private void checkRouting(Plan current, Map<String, SnapshotRef> snapshots) {
    record.phase("routing");
    current
        .sources()
        .keySet()
        .forEach(
            slice -> {
              SnapshotRef snapshot = snapshots.get(slice);
              long whole =
                  scopeCount(snapshot, request().scope(Optional.empty(), Optional.empty()));
              long routed =
                  current.targets().stream()
                      .flatMap(shard -> shard.parts().stream())
                      .filter(part -> part.slice().equals(slice))
                      .mapToLong(
                          part ->
                              scopeCount(
                                  snapshot,
                                  request().scope(part.filterRange(), current.routeField())))
                      .sum();
              if (whole != routed) {
                throw new SolrException(
                    ErrorCode.SERVER_ERROR,
                    "Source shard "
                        + slice
                        + " holds "
                        + whole
                        + " documents in scope but "
                        + routed
                        + " route to target shards; check the route field");
              }
            });
  }

  private long scopeCount(SnapshotRef snapshot, ScopeSpec scope) {
    ModifiableSolrParams params = scope.writeTo(new ModifiableSolrParams());
    params.set(Wire.SNAPSHOT, snapshot.id());
    params.set(Wire.SLICES, 1);
    return ((Number) source.callSync(snapshot.core(), Command.SOURCE_SCOPE, params).get(Wire.COUNT))
        .longValue();
  }

  private List<Assignment> leaders(
      Plan current,
      PhaseSpec.Phase phase,
      Map<String, SnapshotRef> before,
      Map<String, SnapshotRef> after,
      Map<String, Mark> marks) {
    return current.targets().stream()
        .map(
            shard -> {
              Optional<Mark> mark = Optional.ofNullable(marks.get(shard.slice()));
              return new Assignment(
                  shard.slice(),
                  shard.leader(),
                  PhaseSpec.of(record.id(), phase, request(), inPlace, shard, current)
                      .withSnapshots(before, after)
                      .withMarks(
                          new Reconcile.Marks(
                              mark.map(Mark::version).orElse(0L), request().clean()),
                          mark.map(Mark::baseline)));
            })
        .toList();
  }

  private List<Assignment> builders(
      Plan current, Map<String, SnapshotRef> snapshots, long clockFloor) {
    return current.targets().stream()
        .map(
            shard ->
                new Assignment(
                    shard.slice(),
                    shard.leader(),
                    PhaseSpec.of(
                            record.id(),
                            PhaseSpec.Phase.MIRROR_BUILD,
                            request(),
                            inPlace,
                            shard,
                            current)
                        .withSnapshots(snapshots, Map.of())
                        .withMirror(PhaseSpec.MirrorStep.planned(clockFloor))))
        .toList();
  }

  private List<Assignment> rollbacksOf(List<Map<String, Object>> installs) {
    return installs.stream()
        .map(
            install ->
                new Assignment(
                    (String) install.get("shard"),
                    CoreRef.fromMap((Map<?, ?>) install.get("core")),
                    PhaseSpec.forMirrorStep(
                        record.id(),
                        PhaseSpec.Phase.MIRROR_ROLLBACK,
                        request(),
                        PhaseSpec.MirrorStep.fromMap((Map<?, ?>) install.get("step")))))
        .toList();
  }

  private static List<Assignment> phase(List<Assignment> assignments, PhaseSpec.Phase phase) {
    return assignments.stream().map(assignment -> assignment.next(phase)).toList();
  }

  private Map<Assignment, Map<String, Object>> fanOut(String label, List<Assignment> assignments) {
    Round round = round(label, assignments, true);
    if (!round.allSucceeded()) {
      throw round.failure();
    }
    return round.succeeded();
  }

  private Round round(String label, List<Assignment> assignments, boolean failFast) {
    record.phase(label);
    save(true);
    log.info("Reindex job {} entering {}", record.id(), label);
    Map<Assignment, Status> done = new LinkedHashMap<>();
    List<Assignment> started = new ArrayList<>();
    List<CompletableFuture<NamedList<Object>>> starts =
        assignments.stream().map(a -> startOn(a, label)).toList();
    settled(starts.stream());
    for (int i = 0; i < assignments.size(); i++) {
      try {
        Rpc.join(starts.get(i));
        started.add(assignments.get(i));
      } catch (RuntimeException e) {
        done.put(assignments.get(i), new Status(FAILED, Map.of(), Failures.describe(e)));
      }
    }
    if (failFast && !done.isEmpty()) {
      abortTargets(cores(started));
    }
    Optional<CancellationException> cancelled = awaitAll(label, started, done, failFast);
    return new Round(label, assignments, done, cancelled);
  }

  private CompletableFuture<NamedList<Object>> startOn(Assignment assignment, String label) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.SPEC, assignment.spec().toJson());
    params.set(Wire.STEP, label);
    return target.call(assignment.core(), Command.TARGET_RUN, params);
  }

  private Optional<CancellationException> awaitAll(
      String label, List<Assignment> assignments, Map<Assignment, Status> done, boolean failFast) {
    Map<Assignment, Integer> failures = new LinkedHashMap<>();
    Optional<CancellationException> cancelled = Optional.empty();
    boolean aborted = failFast && done.size() > 0;
    while (assignments.stream().anyMatch(a -> !done.containsKey(a))) {
      Sleeps.sleep(POLL);
      if (cancelled.isEmpty() && failFast) {
        cancelled = unwanted();
        if (cancelled.isPresent() && !aborted) {
          abortTargets(cores(assignments));
          aborted = true;
        }
      }
      renewSnapshots();
      Map<Assignment, CompletableFuture<NamedList<Object>>> polls = new LinkedHashMap<>();
      assignments.stream()
          .filter(a -> !done.containsKey(a))
          .forEach(a -> polls.put(a, poll(a, label)));
      for (Map.Entry<Assignment, CompletableFuture<NamedList<Object>>> poll : polls.entrySet()) {
        Assignment assignment = poll.getKey();
        Map<String, Object> status;
        try {
          status = Rpc.map(Rpc.join(poll.getValue()));
          failures.remove(assignment);
        } catch (RuntimeException e) {
          if (failures.merge(assignment, 1, Integer::sum) >= MAX_POLL_FAILURES) {
            done.put(assignment, new Status("unreachable", Map.of(), Failures.describe(e)));
            if (failFast && !aborted) {
              abortTargets(cores(assignments));
              aborted = true;
            }
          }
          continue;
        }
        record.shard(assignment.label(), status);
        String state = Objects.toString(status.get(Wire.STATE), "running");
        if (state.equals(FAILED)) {
          done.put(
              assignment,
              new Status(
                  state, Map.of(), Objects.toString(status.get(Wire.ERROR), "unknown error")));
          if (failFast && !aborted) {
            abortTargets(cores(assignments));
            aborted = true;
          }
        } else if (state.equals(SUCCEEDED)) {
          done.put(assignment, new Status(state, asMap(status.get(Wire.RESULT)), null));
        }
      }
      save(false);
    }
    return cancelled;
  }

  private static List<CoreRef> cores(List<Assignment> assignments) {
    return assignments.stream().map(Assignment::core).toList();
  }

  private CompletableFuture<NamedList<Object>> poll(Assignment assignment, String label) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.JOB, record.id());
    params.set(Wire.STEP, label);
    return target.call(assignment.core(), Command.TARGET_STATUS, params);
  }

  private Optional<CancellationException> unwanted() {
    if (store.wanted(record.collection(), record.id())) {
      return Optional.empty();
    }
    return Optional.of(
        new CancellationException(
            store.ownedBy(record.collection(), record.id())
                ? "Job " + record.id() + " was aborted"
                : "Job " + record.id() + " lost its ZooKeeper ownership"));
  }

  private void renewSnapshots() {
    Duration interval = request().lease().dividedBy(3);
    if (!renewals.isDone() || Instant.now().isBefore(lastRenewal.plus(interval))) {
      return;
    }
    lastRenewal = Instant.now();
    renewals = onPinned(Command.SOURCE_RENEW, "Could not renew a snapshot");
  }

  private void abortTargets(List<CoreRef> cores) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.JOB, record.id());
    awaitQuietly(
        cores.stream()
            .distinct()
            .map(
                core ->
                    bestEffort(
                        target.call(core, Command.TARGET_ABORT, params),
                        "Could not abort on " + core.core())));
  }

  private void commitSource() {
    if (request().commitSource()) {
      renewSnapshots();
      commit(source, sourceState.get(), request().source().collection(), false);
    }
  }

  private void commitTarget() {
    record.phase("commit");
    save(true);
    renewSnapshots();
    commit(target, targetState.get(), record.collection(), true);
  }

  private static void commit(Rpc rpc, ClusterState state, String collection, boolean openSearcher) {
    CoreRef core =
        state.getCollection(collection).getActiveSlices().stream()
            .map(slice -> slice.getLeader())
            .filter(Objects::nonNull)
            .findFirst()
            .map(CoreRef::of)
            .orElseThrow(
                () ->
                    new SolrException(
                        ErrorCode.SERVICE_UNAVAILABLE, collection + " has no leader"));
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("commit", true);
    params.set("openSearcher", openSearcher);
    params.set("waitSearcher", true);
    Rpc.join(rpc.post(core, "/update", params));
  }

  private void setReadOnly(boolean readOnly) {
    admin(
        CollectionAdminRequest.modifyCollection(record.collection(), Map.of("readOnly", readOnly)));
  }

  private void admin(CollectionAdminRequest<?> request) {
    String baseUrl =
        replicasOf(targetState.get().getCollection(record.collection()))
            .findFirst()
            .orElseThrow()
            .getBaseUrl();
    target.admin(baseUrl, "/admin/collections", new ModifiableSolrParams(request.getParams()));
  }

  private void settle() {
    record.phase("settle");
    save(true);
    Instant end = Instant.now().plus(request().settle());
    while (Instant.now().isBefore(end)) {
      unwanted()
          .ifPresent(
              e -> {
                throw e;
              });
      renewSnapshots();
      Sleeps.sleep(POLL);
    }
  }

  private void release() {
    awaitQuietly(Stream.of(onPinned(Command.SOURCE_RELEASE, "Could not release a snapshot")));
  }

  private CompletableFuture<Void> onPinned(Command command, String failure) {
    return CompletableFuture.allOf(
        pinned.stream()
            .map(
                p -> {
                  ModifiableSolrParams params = new ModifiableSolrParams();
                  params.set(Wire.SNAPSHOT, p.id());
                  return bestEffort(
                      p.rpc().call(p.core(), command, params), failure + " " + p.id());
                })
            .toArray(CompletableFuture[]::new));
  }

  private CompletableFuture<Void> bestEffort(CompletableFuture<?> call, String failure) {
    return call.handle(
        (ignored, error) -> {
          if (error != null) {
            log.warn("{} (job {})", failure, record.id(), error);
          }
          return null;
        });
  }

  private static void settled(Stream<? extends CompletableFuture<?>> calls) {
    CompletableFuture.allOf(
            calls
                .map(call -> call.handle((value, error) -> null))
                .toArray(CompletableFuture[]::new))
        .join();
  }

  private static void awaitQuietly(Stream<CompletableFuture<Void>> calls) {
    CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new))
        .completeOnTimeout(null, BEST_EFFORT_WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .join();
  }

  private void finish(JobRecord.State state, Map<String, Object> result, String error) {
    record.finish(state, result, error);
    save(true);
    log.info("Reindex job {} finished {}{}", record.id(), state, error == null ? "" : ": " + error);
  }

  private void save(boolean force) {
    if (force || Instant.now().isAfter(lastSave.plus(SAVE_INTERVAL))) {
      lastSave = Instant.now();
      store.save(record.collection(), record.id(), record.toMap());
    }
  }

  private ReindexRequest request() {
    return record.request();
  }

  private Map<String, Object> describe(Rpc rpc, CoreRef core) {
    try {
      return Rpc.map(
          rpc.callSync(
              core,
              rpc == source ? Command.SOURCE_DESCRIBE : Command.TARGET_DESCRIBE,
              new ModifiableSolrParams()));
    } catch (RuntimeException e) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          "The reindex handler on " + core.core() + " did not answer: " + Failures.describe(e),
          e);
    }
  }

  private static Stream<Replica> replicasOf(DocCollection collection) {
    return collection.getSlices().stream().flatMap(slice -> slice.getReplicas().stream());
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new SolrException(ErrorCode.BAD_REQUEST, message);
    }
  }

  private static void requireProtocol(Map<String, Object> info, String side) {
    if (!(info.get("protocol") instanceof Number protocol)
        || protocol.intValue() != SourceEndpoint.PROTOCOL) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "The " + side + " runs an incompatible reindex plugin version");
    }
  }

  private static Map<String, Object> summarize(Map<Assignment, Map<String, Object>> results) {
    Map<String, Object> totals = new LinkedHashMap<>();
    Map<String, Object> shards = new LinkedHashMap<>();
    results.forEach(
        (assignment, result) -> {
          shards.put(assignment.label(), result);
          result.forEach(
              (key, value) -> {
                if (value instanceof Number number) {
                  totals.merge(key, number.longValue(), (a, b) -> (Long) a + (Long) b);
                }
              });
        });
    totals.put("shards", shards);
    return totals;
  }

  private static long total(Map<String, Object> result, String key) {
    return result.get(key) instanceof Number number ? number.longValue() : 0;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object value) {
    return value instanceof NamedList<?> list ? Rpc.map(list) : (Map<String, Object>) value;
  }

  private record Mark(long version, String baseline, boolean empty) {}

  private record Pinned(Rpc rpc, CoreRef core, String id) {}

  private record Status(String state, Map<String, Object> result, String error) {}

  private record Round(
      String label,
      List<Assignment> assignments,
      Map<Assignment, Status> done,
      Optional<CancellationException> cancelled) {

    boolean allSucceeded() {
      return cancelled.isEmpty()
          && assignments.stream()
              .allMatch(a -> done.containsKey(a) && done.get(a).state().equals(SUCCEEDED));
    }

    Map<Assignment, Map<String, Object>> succeeded() {
      Map<Assignment, Map<String, Object>> results = new LinkedHashMap<>();
      assignments.stream()
          .filter(a -> done.containsKey(a) && done.get(a).state().equals(SUCCEEDED))
          .forEach(a -> results.put(a, done.get(a).result()));
      return results;
    }

    Map<String, String> failures() {
      Map<String, String> failures = new LinkedHashMap<>();
      assignments.stream()
          .filter(a -> !done.containsKey(a) || !done.get(a).state().equals(SUCCEEDED))
          .forEach(
              a ->
                  failures.put(
                      a.label(),
                      Optional.ofNullable(done.get(a)).map(Status::error).orElse("no answer")));
      return failures;
    }

    RuntimeException failure() {
      return cancelled.isPresent()
          ? cancelled.get()
          : new SolrException(ErrorCode.SERVER_ERROR, "Step " + label + " failed on " + failures());
    }
  }

  record Assignment(String shard, CoreRef core, PhaseSpec spec) {

    String label() {
      return shard + "/" + core.core();
    }

    Assignment next(PhaseSpec.Phase phase) {
      return new Assignment(shard, core, spec.with(phase));
    }

    Assignment installing(Map<String, Object> built) {
      return new Assignment(
          shard,
          core,
          spec.with(PhaseSpec.Phase.MIRROR_INSTALL)
              .withMirror(
                  spec.mirrorStep()
                      .withBuild(
                          (String) built.get("previous"),
                          (String) built.get("built"),
                          ((Number) built.get(Wire.COUNT)).longValue())));
    }

    Map<String, Object> toMap() {
      return Map.of("shard", shard, "core", core.toMap(), "step", spec.mirrorStep().toMap());
    }
  }
}
