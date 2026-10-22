package com.example.solr.reindex;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import lombok.RequiredArgsConstructor;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.core.CoreContainer;
import org.apache.solr.core.SolrCore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RequiredArgsConstructor
final class TargetTasks implements Closeable {

  private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
  private static final Duration RETENTION = Duration.ofHours(1);

  private final ConcurrentMap<String, Task> tasks = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> mirroring = new ConcurrentHashMap<>();
  private final CoreContainer container;
  private final Executor io;
  private final SourceSnapshots snapshots;

  void start(String coreName, String step, PhaseSpec spec, Rpc source, BooleanSupplier wanted) {
    String key = key(spec.job(), coreName, step);
    if (spec.phase().mirror() && mirroring.putIfAbsent(coreName, key) != null) {
      throw new SolrException(
          ErrorCode.CONFLICT, "Another mirror step is still running on " + coreName);
    }
    Task task = new Task(coreName, spec, wanted);
    if (tasks.putIfAbsent(key, task) != null) {
      mirroring.remove(coreName, key);
      throw new SolrException(ErrorCode.CONFLICT, "Step " + step + " already started");
    }
    task.result =
        CompletableFuture.supplyAsync(() -> execute(coreName, task, source), io)
            .whenComplete(
                (result, error) -> {
                  task.finished.set(Instant.now());
                  mirroring.remove(coreName, key);
                  if (error != null) {
                    log.error(
                        "Reindex job {} step {} failed on {}", spec.job(), step, coreName, error);
                  }
                });
  }

  Map<String, Object> status(String job, String coreName, String step) {
    Task task = tasks.get(key(job, coreName, step));
    if (task == null) {
      throw new SolrException(
          ErrorCode.NOT_FOUND, "No step " + step + " of job " + job + " on " + coreName);
    }
    Map<String, Object> status = new LinkedHashMap<>();
    status.put("progress", task.progress.toMap());
    CompletableFuture<Map<String, Object>> result = task.result;
    if (result == null || !result.isDone()) {
      status.put(Wire.STATE, "running");
    } else if (result.isCompletedExceptionally()) {
      status.put(Wire.STATE, "failed");
      status.put(Wire.ERROR, Failures.describe(result));
    } else {
      status.put(Wire.STATE, "succeeded");
      status.put(Wire.RESULT, result.join());
    }
    return status;
  }

  boolean busy(String coreName) {
    return tasks.values().stream()
        .anyMatch(task -> task.coreName.equals(coreName) && task.finished.get() == null);
  }

  void abort(String job) {
    tasks.values().stream()
        .filter(task -> task.spec.job().equals(job))
        .forEach(task -> task.cancellation.abort("Job " + job + " aborted"));
  }

  void abandonUnwanted() {
    tasks.values().stream()
        .filter(task -> task.finished.get() == null && !task.wanted.getAsBoolean())
        .forEach(
            task -> task.cancellation.abort("Job " + task.spec.job() + " is no longer running"));
  }

  void evict() {
    Instant cutoff = Instant.now().minus(RETENTION);
    tasks
        .entrySet()
        .removeIf(
            entry -> {
              Instant finished = entry.getValue().finished.get();
              return finished != null && finished.isBefore(cutoff);
            });
  }

  @Override
  public void close() {
    tasks.values().forEach(task -> task.cancellation.abort("Node shutting down"));
  }

  private Map<String, Object> execute(String coreName, Task task, Rpc source) {
    try (SolrCore core = container.getCore(coreName)) {
      if (core == null) {
        throw new SolrException(ErrorCode.NOT_FOUND, "Core " + coreName + " is not loaded");
      }
      return switch (task.spec.phase()) {
        case MIRROR_BUILD, MIRROR_INSTALL, MIRROR_ROLLBACK, MIRROR_COMMIT ->
            new MirrorShard(core, task.spec, source, io, task.cancellation, task.progress).run();
        case REPAIR ->
            new RepairShard(
                    core,
                    task.spec,
                    new SourceClient(task.spec, source, io),
                    new CasWriter(
                        core, task.spec.request().chain(), task.spec.request().skipFields()),
                    task.cancellation,
                    task.progress)
                .run();
        default ->
            new ReprocessShard(
                    core, task.spec, source, io, task.cancellation, task.progress, snapshots)
                .run();
      };
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String key(String job, String core, String step) {
    return job + '/' + core + '/' + step;
  }

  private static final class Task {
    private final String coreName;
    private final PhaseSpec spec;
    private final BooleanSupplier wanted;
    private final Progress progress = new Progress();
    private final Cancellation cancellation = new Cancellation();
    private final AtomicReference<Instant> finished = new AtomicReference<>();
    private volatile CompletableFuture<Map<String, Object>> result;

    Task(String coreName, PhaseSpec spec, BooleanSupplier wanted) {
      this.coreName = coreName;
      this.spec = spec;
      this.wanted = wanted;
    }
  }
}
