package com.example.solr.reindex;

import com.example.solr.reindex.cluster.Clusters;
import com.example.solr.reindex.cluster.Clusters.Source;
import com.example.solr.reindex.target.Coordinator;
import com.example.solr.reindex.target.Worker;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.core.CloseHook;
import org.apache.solr.core.SolrCore;
import org.apache.solr.handler.RequestHandlerBase;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.security.AuthorizationContext;
import org.apache.solr.security.PermissionNameProvider;
import org.apache.solr.util.plugin.SolrCoreAware;

/**
 * The reindex endpoint. Register it as /reindex in the config set of every collection involved, on
 * both clusters. Users call start, status and abort on the target collection; work.* and snapshot.*
 * are node-to-node calls made by running jobs.
 */
public final class ReindexHandler extends RequestHandlerBase
    implements SolrCoreAware, PermissionNameProvider {

  private static final List<String> FINISHED = List.of("DONE", "FAILED", "ABORTED");

  private Map<String, Source> sources = Map.of();
  private boolean allowAdHocSources;
  private ReindexNode node;

  @Override
  public void init(NamedList<?> args) {
    super.init(args);
    sources = Clusters.configured(args);
    allowAdHocSources = Boolean.TRUE.equals(args.get("allowAdHocSources"));
  }

  @Override
  public void inform(SolrCore core) {
    node = ReindexNode.of(core.getCoreContainer());
    core.addCloseHook(
        new CloseHook() {
          @Override
          public void preClose(SolrCore closing) {
            node.snapshots().releaseFor(closing);
          }
        });
  }

  @Override
  public void handleRequestBody(SolrQueryRequest req, SolrQueryResponse rsp) {
    SolrCore core = req.getCore();
    String collection = core.getCoreDescriptor().getCollectionName();
    if (collection == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "The reindex handler requires SolrCloud");
    }
    SolrParams params = req.getParams();
    switch (params.get("command", "status")) {
      case "start" -> rsp.add("job", start(collection, params));
      case "status" -> rsp.add("status", node.jobs().load(collection).orElse(Map.of()));
      case "abort" -> rsp.add("abortRequested", node.jobs().requestAbort(collection));
      case "work" -> work(core, collection, params);
      case "work.status" -> rsp.add("status", workerStatus(params));
      case "work.abort" -> worker(params).ifPresent(Worker::abort);
      case "snapshot.pin" ->
          node.snapshots()
              .pin(core, Duration.ofSeconds(params.getLong("lease", 600)))
              .forEach(rsp::add);
      case "snapshot.select" ->
          node.snapshots().select(core, params.required().get("snapshot"), params, rsp);
      case "snapshot.release" -> node.snapshots().release(params.required().get("snapshot"));
      default -> throw new SolrException(ErrorCode.BAD_REQUEST, "Unknown command");
    }
  }

  @Override
  public String getDescription() {
    return "Solr to Solr reindexing across SolrCloud clusters: mirror, reprocess and repair";
  }

  @Override
  public Name getPermissionName(AuthorizationContext request) {
    String command = request.getParams().get("command", "status");
    return command.equals("status") || command.startsWith("snapshot.")
        ? Name.READ_PERM
        : Name.COLL_EDIT_PERM;
  }

  @SuppressWarnings("unchecked")
  private String start(String collection, SolrParams params) {
    Optional<Map<String, Object>> previous = node.jobs().load(collection);
    ReindexRequest request = ReindexRequest.of(params);
    if (request.resume()) {
      Map<String, Object> last =
          previous
              .filter(p -> List.of("FAILED", "ABORTED", "LOST").contains(p.get("state")))
              .orElseThrow(
                  () -> new SolrException(ErrorCode.BAD_REQUEST, "No interrupted job to resume"));
      ModifiableSolrParams resumed =
          new ModifiableSolrParams(
              ReindexRequest.fromMap((Map<String, Object>) last.get("request")).params());
      resumed.set("resume", true);
      request = ReindexRequest.of(resumed);
    }
    return new Coordinator(
            node, collection, request, request.source(sources, allowAdHocSources), previous)
        .start();
  }

  private void work(SolrCore core, String collection, SolrParams params) {
    Worker.Assignment assignment = Worker.Assignment.of(params);
    ReindexRequest request = ReindexRequest.of(params);
    Worker worker =
        new Worker(
            assignment,
            request,
            node.clusters().connect(request.source(sources, allowAdHocSources)),
            node.clusters().local(),
            collection,
            core.getLatestSchema(),
            node.executor(),
            () -> node.jobs().owns(collection, assignment.job()));
    node.workers().put(key(assignment.job(), assignment.shard()), worker);
    node.executor().execute(worker);
  }

  private Map<String, Object> workerStatus(SolrParams params) {
    return worker(params)
        .map(
            worker -> {
              Map<String, Object> status = worker.status();
              if (FINISHED.contains(status.get("state"))) {
                node.workers().remove(key(params.get("job"), params.get("shard")));
              }
              return status;
            })
        .orElse(Map.of("state", "FAILED", "error", "The worker is gone; its node restarted"));
  }

  private Optional<Worker> worker(SolrParams params) {
    return Optional.ofNullable(
        node.workers().get(key(params.required().get("job"), params.required().get("shard"))));
  }

  private static String key(String job, String shard) {
    return job + '/' + shard;
  }
}
