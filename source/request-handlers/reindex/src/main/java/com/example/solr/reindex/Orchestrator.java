package com.example.solr.reindex;

import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.ClusterState;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class Orchestrator implements Runnable {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final Duration POLL = Duration.ofMillis(500);

  private final JobRecord record;
  private final JobStore store;
  private final Rpc target;
  private final Rpc source;
  private final Supplier<ClusterState> targetState;
  private final Supplier<ClusterState> sourceState;
  private final List<SnapshotRef> pinned = new CopyOnWriteArrayList<>();
  private volatile NamedList<Object> sourceInfo;

  Orchestrator(JobRecord record, NodeServices services, String handler) {
    this.record = record;
    this.store = services.jobStore();
    this.target = services.local(handler);
    this.source = services.source(record.request().source());
    this.targetState = services.localState();
    this.sourceState = services.sourceState(record.request().source());
  }

  @Override
  public void run() {
    try {
      Map<String, Object> result = request().mode() == Mode.MIRROR ? mirror() : reprocess();
      long problems = total(result, "missing") + total(result, "extra");
      if (problems == 0 || request().dryRun()) {
        finish(JobRecord.State.SUCCEEDED, result, null);
      } else {
        finish(
            JobRecord.State.FAILED,
            result,
            "Verification found "
                + total(result, "missing")
                + " missing and "
                + total(result, "extra")
                + " unexpected documents");
      }
    } catch (CancellationException e) {
      finish(JobRecord.State.ABORTED, Map.of(), e.getMessage());
    } catch (RuntimeException | Error e) {
      log.error("Reindex job {} failed", record.id(), e);
      finish(JobRecord.State.FAILED, Map.of(), describe(e));
    } finally {
      release();
      store.release(record.collection(), record.id());
    }
  }

  private Map<String, Object> reprocess() {
    Plan plan = plan();
    boolean inPlace = request().inPlace(record.collection());
    Map<String, Long> copyMarks = marks(plan, "mark-copy");
    commitSource();
    Map<String, SnapshotRef> before = pin(plan, "snapshot");
    if (before.values().stream().anyMatch(SnapshotRef::blocks)) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "reprocess does not support nested documents; use mirror");
    }
    if (request().dryRun()) {
      return summarize(
          fanOut(
              "diff", leaders(plan, PhaseSpec.Phase.DIFF, before, before, copyMarks, copyMarks)));
    }
    fanOut("copy", leaders(plan, PhaseSpec.Phase.COPY, before, Map.of(), copyMarks, copyMarks));
    if (inPlace) {
      commitTarget();
      return summarize(
          fanOut(
              "verify",
              leaders(plan, PhaseSpec.Phase.VERIFY, before, before, copyMarks, copyMarks)));
    }
    Map<String, Long> convergeMarks = marks(plan, "mark-converge");
    settle();
    commitSource();
    Map<String, SnapshotRef> after = pin(plan, "snapshot");
    fanOut(
        "catch-up",
        leaders(plan, PhaseSpec.Phase.CATCH_UP, before, after, copyMarks, convergeMarks));
    commitTarget();
    fanOut("sweep", leaders(plan, PhaseSpec.Phase.SWEEP, before, after, copyMarks, convergeMarks));
    commitTarget();
    return summarize(
        fanOut(
            "verify",
            leaders(plan, PhaseSpec.Phase.VERIFY, before, after, copyMarks, convergeMarks)));
  }

  private Map<String, Object> mirror() {
    Plan plan = plan();
    Map<String, Object> targetInfo = describeTarget(plan);
    setReadOnly(true);
    try {
      commitSource();
      Map<String, SnapshotRef> snapshots = pin(plan, "snapshot");
      requireCompatible(targetInfo);
      Map<Assignment, Map<String, Object>> builds =
          fanOut("build", replicas(plan, PhaseSpec.Phase.MIRROR_BUILD, snapshots));
      Map<Assignment, String> previous =
          builds.entrySet().stream()
              .collect(
                  Collectors.toMap(Map.Entry::getKey, e -> (String) e.getValue().get("previous")));
      Map<Assignment, Map<String, Object>> installs;
      try {
        installs =
            fanOut(
                "install",
                builds.entrySet().stream()
                    .map(
                        e ->
                            e.getKey()
                                .next(
                                    PhaseSpec.Phase.MIRROR_INSTALL,
                                    (String) e.getValue().get("index"),
                                    ((Number) e.getValue().get(Wire.COUNT)).longValue()))
                    .toList());
      } catch (RuntimeException e) {
        fanOut(
            "rollback",
            previous.entrySet().stream()
                .map(p -> p.getKey().next(PhaseSpec.Phase.MIRROR_ROLLBACK, p.getValue(), 0))
                .toList());
        throw e;
      }
      fanOut(
          "cleanup",
          previous.entrySet().stream()
              .map(p -> p.getKey().next(PhaseSpec.Phase.MIRROR_COMMIT, p.getValue(), 0))
              .toList());
      return summarize(installs);
    } finally {
      setReadOnly(false);
    }
  }

  private Plan plan() {
    return Plan.of(
        sourceState.get(),
        request().source().collection(),
        targetState.get(),
        record.collection(),
        record.id());
  }

  private Map<String, Long> marks(Plan plan, String label) {
    return fanOut(
            label, leaders(plan, PhaseSpec.Phase.MARK, Map.of(), Map.of(), Map.of(), Map.of()))
        .entrySet()
        .stream()
        .collect(
            Collectors.toMap(
                e -> e.getKey().shard(), e -> ((Number) e.getValue().get("mark")).longValue()));
  }

  private Map<String, SnapshotRef> pin(Plan plan, String label) {
    record.phase(label);
    save();
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set(Wire.LEASE, Long.toString(request().lease().toSeconds()));
    Map<String, CompletableFuture<NamedList<Object>>> calls = new LinkedHashMap<>();
    plan.sources()
        .forEach((slice, core) -> calls.put(slice, source.call(core, Command.SOURCE_PIN, params)));
    Map<String, SnapshotRef> snapshots = new LinkedHashMap<>();
    calls.forEach(
        (slice, call) -> {
          NamedList<Object> response = Rpc.join(call);
          SnapshotRef snapshot = SnapshotRef.of(plan.sources().get(slice), response);
          pinned.add(snapshot);
          if (!Boolean.TRUE.equals(response.get("uniqueKeyIsString"))) {
            throw new SolrException(
                ErrorCode.BAD_REQUEST, "Source uniqueKey must be a string field");
          }
          record.shard(
              slice, Map.of("snapshot", snapshot.id(), "maxVersion", snapshot.maxVersion()));
          snapshots.put(slice, snapshot);
          sourceInfo = response;
        });
    return snapshots;
  }

  private void requireCompatible(Map<String, Object> targetInfo) {
    if (!Objects.equals(sourceInfo.get("schemaHash"), targetInfo.get("schemaHash"))) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "mirror needs identical schemas on source and target");
    }
    int sourceMajor = ((Number) sourceInfo.get("luceneMajor")).intValue();
    int targetMajor = ((Number) targetInfo.get("luceneMajor")).intValue();
    if (sourceMajor > targetMajor) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          "Lucene "
              + targetMajor
              + " on the target cannot read Lucene "
              + sourceMajor
              + " segments");
    }
  }

  private Map<String, Object> describeTarget(Plan plan) {
    NamedList<Object> info =
        target.callSync(
            plan.targets().getFirst().leader(),
            Command.TARGET_DESCRIBE,
            new ModifiableSolrParams());
    return Rpc.map(info);
  }

  private List<Assignment> leaders(
      Plan plan,
      PhaseSpec.Phase phase,
      Map<String, SnapshotRef> before,
      Map<String, SnapshotRef> after,
      Map<String, Long> copyMarks,
      Map<String, Long> convergeMarks) {
    return plan.targets().stream()
        .map(
            shard ->
                new Assignment(
                    shard.slice(),
                    shard.leader(),
                    PhaseSpec.of(record.id(), phase, request(), shard, plan)
                        .withSnapshots(before, after)
                        .withMarks(
                            new Reconcile.Marks(
                                copyMarks.getOrDefault(shard.slice(), 0L),
                                convergeMarks.getOrDefault(shard.slice(), 0L),
                                request().clean()))))
        .toList();
  }

  private List<Assignment> replicas(
      Plan plan, PhaseSpec.Phase phase, Map<String, SnapshotRef> snapshots) {
    return plan.targets().stream()
        .flatMap(
            shard ->
                shard.replicas().stream()
                    .map(
                        core ->
                            new Assignment(
                                shard.slice(),
                                core,
                                PhaseSpec.of(record.id(), phase, request(), shard, plan)
                                    .withSnapshots(snapshots, Map.of()))))
        .toList();
  }

  private Map<Assignment, Map<String, Object>> fanOut(String label, List<Assignment> assignments) {
    record.phase(label);
    save();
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
      return await(label, assignments);
    } catch (RuntimeException e) {
      abortTargets(assignments);
      throw e;
    }
  }

  private Map<Assignment, Map<String, Object>> await(String label, List<Assignment> assignments) {
    while (true) {
      sleep(POLL);
      if (!store.wanted(record.collection(), record.id())) {
        throw new CancellationException("Job " + record.id() + " was aborted");
      }
      Map<Assignment, CompletableFuture<NamedList<Object>>> polls = new LinkedHashMap<>();
      assignments.forEach(
          a -> {
            ModifiableSolrParams params = new ModifiableSolrParams();
            params.set(Wire.JOB, record.id());
            params.set(Wire.STEP, label);
            polls.put(a, target.call(a.core(), Command.TARGET_STATUS, params));
          });
      Map<Assignment, Map<String, Object>> results = new LinkedHashMap<>();
      for (Map.Entry<Assignment, CompletableFuture<NamedList<Object>>> poll : polls.entrySet()) {
        Map<String, Object> status = Rpc.map(Rpc.join(poll.getValue()));
        Assignment assignment = poll.getKey();
        record.shard(assignment.label(), status);
        switch ((String) status.get(Wire.STATE)) {
          case "failed" ->
              throw new SolrException(
                  ErrorCode.SERVER_ERROR,
                  assignment.label()
                      + " failed during "
                      + assignment.spec().phase()
                      + ": "
                      + status.get(Wire.ERROR));
          case "succeeded" -> results.put(assignment, asMap(status.get(Wire.RESULT)));
          default -> {}
        }
      }
      save();
      if (results.size() == assignments.size()) {
        return results;
      }
    }
  }

  private void abortTargets(List<Assignment> assignments) {
    assignments.stream()
        .map(Assignment::core)
        .distinct()
        .forEach(
            core -> {
              ModifiableSolrParams params = new ModifiableSolrParams();
              params.set(Wire.JOB, record.id());
              target
                  .call(core, Command.TARGET_ABORT, params)
                  .exceptionally(
                      error -> {
                        log.warn("Could not abort job {} on {}", record.id(), core.core(), error);
                        return null;
                      });
            });
  }

  private void commitSource() {
    if (request().commitSource()) {
      commit(source, sourceState.get(), request().source().collection(), false);
    }
  }

  private void commitTarget() {
    record.phase("commit");
    save();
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
    save();
    sleep(request().settle());
  }

  private void release() {
    pinned.forEach(
        snapshot -> {
          ModifiableSolrParams params = new ModifiableSolrParams();
          params.set(Wire.SNAPSHOT, snapshot.id());
          source
              .call(snapshot.core(), Command.SOURCE_RELEASE, params)
              .exceptionally(
                  error -> {
                    log.warn("Could not release snapshot {}", snapshot.id(), error);
                    return null;
                  });
        });
  }

  private void finish(JobRecord.State state, Map<String, Object> result, String error) {
    record.finish(state, result, error);
    save();
  }

  private void save() {
    store.save(record.collection(), record.id(), record.toMap());
  }

  private ReindexRequest request() {
    return record.request();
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

  private static String describe(Throwable error) {
    Throwable cause =
        error.getCause() != null && error.getMessage() == null ? error.getCause() : error;
    return cause.getClass().getSimpleName() + ": " + cause.getMessage();
  }

  private static void sleep(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("Interrupted");
    }
  }

  record Assignment(String shard, CoreRef core, PhaseSpec spec) {

    String label() {
      return shard + "/" + core.core();
    }

    Assignment next(PhaseSpec.Phase phase, String index, long expected) {
      return new Assignment(shard, core, spec.with(phase).withIndex(index, expected));
    }
  }
}
