package com.example.solr.reindex;

import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.ClusterState;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class Orchestrator implements Runnable {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final Duration POLL = Duration.ofMillis(500);
  private static final Duration SAVE_INTERVAL = Duration.ofSeconds(5);
  private static final int MAX_POLL_FAILURES = 20;
  private static final Duration BEST_EFFORT_WAIT = Duration.ofSeconds(30);

  private final JobRecord record;
  private final JobStore store;
  private final Rpc target;
  private final Rpc source;
  private final Supplier<ClusterState> targetState;
  private final Supplier<ClusterState> sourceState;
  private final boolean inPlace;
  private final List<Pinned> pinned = new CopyOnWriteArrayList<>();
  private volatile Plan plan;
  private volatile Instant lastSave = Instant.EPOCH;
  private volatile Instant lastRenewal = Instant.now();
  private volatile CompletableFuture<Void> renewals = CompletableFuture.completedFuture(null);

  Orchestrator(JobRecord record, NodeServices services, String handler) {
    this.record = record;
    this.store = services.jobStore();
    this.target = services.local(handler);
    this.source = services.source(record.request().source());
    this.targetState = services.localState();
    this.sourceState = services.sourceState(record.request().source());
    this.inPlace = record.request().inPlace(record.collection());
  }

  void preflight() {
    Plan current = plan();
    Map<String, Object> sourceInfo = describeSource(current);
    requireProtocol(sourceInfo, "source");
    if (!Boolean.TRUE.equals(sourceInfo.get("uniqueKeyIsString"))) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "The source uniqueKey must be a string field");
    }
    if (request().mode() == Mode.MIRROR) {
      Map<String, Object> targetInfo =
          Rpc.map(
              target.callSync(
                  current.targets().getFirst().leader(),
                  Command.TARGET_DESCRIBE,
                  new ModifiableSolrParams()));
      if (!Objects.equals(sourceInfo.get("schemaHash"), targetInfo.get("schemaHash"))) {
        throw new SolrException(
            ErrorCode.BAD_REQUEST, "mirror needs identical schemas on source and target");
      }
      boolean onlyNrt =
          targetState.get().getCollection(record.collection()).getSlices().stream()
              .flatMap(slice -> slice.getReplicas().stream())
              .allMatch(replica -> replica.getType() == Replica.Type.NRT);
      if (!onlyNrt) {
        throw new SolrException(
            ErrorCode.BAD_REQUEST, "mirror needs a target collection made of NRT replicas only");
      }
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

  private Map<String, Object> describeSource(Plan current) {
    try {
      return Rpc.map(
          source.callSync(
              current.sources().values().iterator().next(),
              Command.SOURCE_DESCRIBE,
              new ModifiableSolrParams()));
    } catch (RuntimeException e) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          "The source reindex handler "
              + request().source().handler()
              + " did not answer: "
              + Failures.describe(e),
          e);
    }
  }

  void recoverAbandoned(Optional<Map<String, Object>> previous) {
    previous
        .filter(map -> JobStore.LOST.equals(map.get(Wire.STATE)))
        .filter(map -> Boolean.TRUE.equals(map.get(JobRecord.READ_ONLY_HELD)))
        .ifPresent(
            map -> {
              log.warn(
                  "Restoring writes on {} left read-only by lost job {}",
                  record.collection(),
                  map.get("id"));
              setReadOnly(false);
            });
  }

  @Override
  public void run() {
    log.info(
        "Reindex job {} started on {}: {}", record.id(), record.collection(), request().toMap());
    try {
      Map<String, Object> result = request().mode() == Mode.MIRROR ? mirror() : reprocess();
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
      store.release(record.collection(), record.id());
    }
  }

  private Map<String, Object> reprocess() {
    Plan current = plan();
    if (inPlace) {
      commitSource();
      Map<String, SnapshotRef> before = pin(current);
      Map<String, Mark> none = Map.of();
      if (request().dryRun()) {
        return summarize(
            fanOut("diff", leaders(current, PhaseSpec.Phase.DIFF, before, Map.of(), none, none)));
      }
      fanOut("copy", leaders(current, PhaseSpec.Phase.COPY, before, Map.of(), none, none));
      checkRouting(current, before);
      commitTarget();
      return summarize(
          fanOut("verify", leaders(current, PhaseSpec.Phase.VERIFY, before, before, none, none)));
    }
    Map<String, Mark> copyMarks = marks(current, "mark-copy");
    commitSource();
    Map<String, SnapshotRef> before = pin(current);
    if (request().dryRun()) {
      return summarize(
          fanOut(
              "diff",
              leaders(current, PhaseSpec.Phase.DIFF, before, Map.of(), copyMarks, copyMarks)));
    }
    fanOut("copy", leaders(current, PhaseSpec.Phase.COPY, before, Map.of(), copyMarks, copyMarks));
    checkRouting(current, before);
    Map<String, Mark> convergeMarks = marks(current, "mark-converge");
    settle();
    commitSource();
    Map<String, SnapshotRef> after = pin(current);
    commitTarget();
    fanOut(
        "converge",
        leaders(current, PhaseSpec.Phase.CONVERGE, before, after, copyMarks, convergeMarks));
    commitTarget();
    return summarize(
        fanOut(
            "verify",
            leaders(current, PhaseSpec.Phase.VERIFY, before, after, copyMarks, convergeMarks)));
  }

  private Map<String, Object> mirror() {
    Plan current = plan();
    record.holdReadOnly(true);
    save(true);
    setReadOnly(true);
    try {
      commitSource();
      Map<String, SnapshotRef> snapshots = pin(current);
      long clockFloor =
          snapshots.values().stream().mapToLong(SnapshotRef::maxVersion).max().orElse(0);
      Map<Assignment, Map<String, Object>> builds =
          fanOut("build", replicas(current, PhaseSpec.Phase.MIRROR_BUILD, snapshots));
      Map<Assignment, String> previous =
          builds.entrySet().stream()
              .collect(
                  Collectors.toMap(Map.Entry::getKey, e -> (String) e.getValue().get("previous")));
      List<Assignment> installs =
          builds.entrySet().stream()
              .map(
                  e ->
                      e.getKey()
                          .next(
                              PhaseSpec.Phase.MIRROR_INSTALL,
                              (String) e.getValue().get("index"),
                              ((Number) e.getValue().get(Wire.COUNT)).longValue(),
                              clockFloor))
              .toList();
      Map<Assignment, Map<String, Object>> installed;
      try {
        installed = fanOut("install", installs);
      } catch (RuntimeException e) {
        await("install", installs, false);
        List<Assignment> rollbacks =
            previous.entrySet().stream()
                .map(p -> p.getKey().next(PhaseSpec.Phase.MIRROR_ROLLBACK, p.getValue(), 0, 0))
                .toList();
        start("rollback", rollbacks);
        await("rollback", rollbacks, false);
        throw e;
      }
      List<Assignment> cleanups =
          previous.entrySet().stream()
              .map(p -> p.getKey().next(PhaseSpec.Phase.MIRROR_COMMIT, p.getValue(), 0, 0))
              .toList();
      start("cleanup", cleanups);
      await("cleanup", cleanups, false);
      return summarize(installed);
    } finally {
      if (store.ownedBy(record.collection(), record.id())) {
        setReadOnly(false);
        record.holdReadOnly(false);
        save(true);
      }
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

  private Map<String, Mark> marks(Plan current, String label) {
    Map<Assignment, Map<String, Object>> results =
        fanOut(
            label, leaders(current, PhaseSpec.Phase.MARK, Map.of(), Map.of(), Map.of(), Map.of()));
    Map<String, Mark> marks = new LinkedHashMap<>();
    results.forEach(
        (assignment, result) -> {
          Mark mark =
              new Mark(((Number) result.get("mark")).longValue(), (String) result.get("baseline"));
          pinned.add(new Pinned(target, assignment.core(), mark.baseline()));
          marks.put(assignment.shard(), mark);
        });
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
    Map<String, SnapshotRef> snapshots = new LinkedHashMap<>();
    calls.forEach((slice, call) -> snapshots.put(slice, Rpc.join(call)));
    if (request().mode() == Mode.REPROCESS
        && snapshots.values().stream().anyMatch(SnapshotRef::blocks)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "reprocess does not support nested documents; use mirror");
    }
    return snapshots;
  }

  private void checkRouting(Plan current, Map<String, SnapshotRef> snapshots) {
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
                        + " documents in scope but only "
                        + routed
                        + " route to a target shard; check the route field");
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
      Map<String, Mark> copyMarks,
      Map<String, Mark> convergeMarks) {
    return current.targets().stream()
        .map(
            shard -> {
              Optional<Mark> copy = Optional.ofNullable(copyMarks.get(shard.slice()));
              Optional<Mark> converge = Optional.ofNullable(convergeMarks.get(shard.slice()));
              Optional<String> baseline =
                  (phase == PhaseSpec.Phase.COPY || phase == PhaseSpec.Phase.DIFF ? copy : converge)
                      .map(Mark::baseline);
              return new Assignment(
                  shard.slice(),
                  shard.leader(),
                  PhaseSpec.of(record.id(), phase, request(), inPlace, shard, current)
                      .withSnapshots(before, after)
                      .withMarks(
                          new Reconcile.Marks(
                              copy.map(Mark::version).orElse(0L),
                              converge.map(Mark::version).orElse(0L),
                              request().clean()),
                          baseline));
            })
        .toList();
  }

  private List<Assignment> replicas(
      Plan current, PhaseSpec.Phase phase, Map<String, SnapshotRef> snapshots) {
    return current.targets().stream()
        .flatMap(
            shard ->
                shard.replicas().stream()
                    .map(
                        core ->
                            new Assignment(
                                shard.slice(),
                                core,
                                PhaseSpec.of(record.id(), phase, request(), inPlace, shard, current)
                                    .withSnapshots(snapshots, Map.of()))))
        .toList();
  }

  private Map<Assignment, Map<String, Object>> fanOut(String label, List<Assignment> assignments) {
    start(label, assignments);
    Map<Assignment, Status> statuses = await(label, assignments, true);
    Map<Assignment, Map<String, Object>> results = new LinkedHashMap<>();
    statuses.forEach((assignment, status) -> results.put(assignment, status.result()));
    return results;
  }

  private void start(String label, List<Assignment> assignments) {
    record.phase(label);
    save(true);
    log.info("Reindex job {} entering {}", record.id(), label);
    List<CompletableFuture<NamedList<Object>>> starts =
        assignments.stream()
            .map(
                a -> {
                  ModifiableSolrParams params = new ModifiableSolrParams();
                  params.set(Wire.SPEC, a.spec().toJson());
                  params.set(Wire.STEP, label);
                  return target.call(a.core(), Command.TARGET_RUN, params);
                })
            .toList();
    try {
      starts.forEach(Rpc::join);
    } catch (RuntimeException e) {
      abortTargets(assignments);
      throw e;
    }
  }

  private Map<Assignment, Status> await(
      String label, List<Assignment> assignments, boolean failFast) {
    Map<Assignment, Integer> failures = new LinkedHashMap<>();
    Map<Assignment, Status> done = new LinkedHashMap<>();
    while (done.size() < assignments.size()) {
      sleep(POLL);
      if (failFast && !store.wanted(record.collection(), record.id())) {
        abortTargets(assignments);
        throw new CancellationException("Job " + record.id() + " was aborted");
      }
      renewSnapshots();
      Map<Assignment, CompletableFuture<NamedList<Object>>> polls = new LinkedHashMap<>();
      assignments.stream()
          .filter(a -> !done.containsKey(a))
          .forEach(
              a -> {
                ModifiableSolrParams params = new ModifiableSolrParams();
                params.set(Wire.JOB, record.id());
                params.set(Wire.STEP, label);
                polls.put(a, target.call(a.core(), Command.TARGET_STATUS, params));
              });
      for (Map.Entry<Assignment, CompletableFuture<NamedList<Object>>> poll : polls.entrySet()) {
        Assignment assignment = poll.getKey();
        Map<String, Object> status;
        try {
          status = Rpc.map(Rpc.join(poll.getValue()));
          failures.remove(assignment);
        } catch (RuntimeException e) {
          if (failures.merge(assignment, 1, Integer::sum) >= MAX_POLL_FAILURES) {
            if (failFast) {
              abortTargets(assignments);
              throw e;
            }
            done.put(assignment, new Status("unreachable", Map.of(), Failures.describe(e)));
          }
          continue;
        }
        record.shard(assignment.label(), status);
        String state = Objects.toString(status.get(Wire.STATE), "running");
        if (state.equals("failed")) {
          String error = Objects.toString(status.get(Wire.ERROR), "unknown error");
          if (failFast) {
            abortTargets(assignments);
            throw new SolrException(
                ErrorCode.SERVER_ERROR,
                assignment.label() + " failed during " + label + ": " + error);
          }
          done.put(assignment, new Status(state, Map.of(), error));
        } else if (state.equals("succeeded")) {
          done.put(assignment, new Status(state, asMap(status.get(Wire.RESULT)), null));
        }
      }
      save(false);
    }
    return done;
  }

  private void renewSnapshots() {
    Duration interval = request().lease().dividedBy(3);
    if (!renewals.isDone() || Instant.now().isBefore(lastRenewal.plus(interval))) {
      return;
    }
    lastRenewal = Instant.now();
    renewals = onPinned(Command.SOURCE_RENEW, "Could not renew a snapshot");
  }

  private void abortTargets(List<Assignment> assignments) {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.JOB, record.id());
    awaitQuietly(
        assignments.stream()
            .map(Assignment::core)
            .distinct()
            .map(
                core ->
                    bestEffort(
                        target.call(core, Command.TARGET_ABORT, params),
                        "Could not abort on " + core.core())));
  }

  private void commitSource() {
    if (request().commitSource()) {
      commit(source, sourceState.get(), request().source().collection(), false);
    }
  }

  private void commitTarget() {
    record.phase("commit");
    save(true);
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
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("action", "MODIFYCOLLECTION");
    params.set("collection", record.collection());
    params.set("readOnly", readOnly);
    String baseUrl =
        targetState.get().getCollection(record.collection()).getActiveSlices().stream()
            .flatMap(slice -> slice.getReplicas().stream())
            .findFirst()
            .orElseThrow()
            .getBaseUrl();
    target.admin(baseUrl, "/admin/collections", params);
  }

  private void settle() {
    record.phase("settle");
    save(true);
    Instant end = Instant.now().plus(request().settle());
    while (Instant.now().isBefore(end)) {
      if (!store.wanted(record.collection(), record.id())) {
        throw new CancellationException("Job " + record.id() + " was aborted");
      }
      sleep(POLL);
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

  private static void sleep(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("Interrupted");
    }
  }

  private record Mark(long version, String baseline) {}

  private record Pinned(Rpc rpc, CoreRef core, String id) {}

  private record Status(String state, Map<String, Object> result, String error) {}

  record Assignment(String shard, CoreRef core, PhaseSpec spec) {

    String label() {
      return shard + "/" + core.core();
    }

    Assignment next(PhaseSpec.Phase phase, String index, long expected, long clockFloor) {
      return new Assignment(shard, core, spec.with(phase).withIndex(index, expected, clockFloor));
    }
  }
}
