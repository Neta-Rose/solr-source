/*
 * Fast, hermetic reindexing for SolrCloud collections.
 *
 * Register this handler (for example at /reindex) in the config set of every collection that
 * takes part, on the source cluster and on the target cluster alike, then drive it the way the
 * DataImportHandler was driven:
 *
 *   /solr/<target>/reindex?command=start&source.zkHost=...&source.collection=...&fq=...
 *   /solr/<target>/reindex?command=status
 *   /solr/<target>/reindex?command=abort
 *
 * mode=reprocess (default) re-runs the target update chain and analysis over the stored fields of
 * every source document in scope (q, fq). Each target shard leader pulls only its own hash range,
 * straight from a pinned commit of the matching source shards, in parallel slices, and writes it
 * through the local chain on many threads with optimistic concurrency. A target document that
 * changed after the job began always wins over the copy, so writes never pause. Changes made on
 * the source while the job runs are caught up from a second pinned commit, documents deleted at
 * the source are swept (clean=true also removes target-only documents), and the job only succeeds
 * when an id-by-id comparison against the source finds nothing missing or unexpected.
 * dryRun=true performs that comparison alone.
 *
 * mode=mirror copies segment files instead of documents, for populating a collection with the
 * same schema (for example a test cluster) with no analysis at all. Segments outside the scope
 * are skipped, partial segments are filtered with addIndexes, every file is checksummed, and all
 * replicas switch to the new index together or roll back together.
 *
 * Job state lives in ZooKeeper, so status and abort work from any node, at most one job runs per
 * collection, and work stops if the coordinating node disappears.
 */
package com.example.solr.reindex;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.apache.solr.cloud.CloudDescriptor;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.core.CloseHook;
import org.apache.solr.core.SolrCore;
import org.apache.solr.handler.RequestHandlerBase;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.security.AuthorizationContext;
import org.apache.solr.security.PermissionNameProvider;
import org.apache.solr.util.plugin.SolrCoreAware;

public final class ReindexHandler extends RequestHandlerBase implements SolrCoreAware {

  private NodeServices services;
  private SourceEndpoint sourceEndpoint;

  @Override
  public void inform(SolrCore core) {
    services = NodeServices.of(core.getCoreContainer());
    sourceEndpoint = new SourceEndpoint(services.snapshots());
    core.addCloseHook(
        new CloseHook() {
          @Override
          public void preClose(SolrCore closing) {
            services.releaseFor(closing);
          }
        });
  }

  @Override
  public void handleRequestBody(SolrQueryRequest req, SolrQueryResponse rsp) throws IOException {
    SolrCore core = req.getCore();
    CloudDescriptor cloud = core.getCoreDescriptor().getCloudDescriptor();
    if (cloud == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "The reindex handler requires SolrCloud");
    }
    SolrParams params = req.getParams();
    Command command = Command.parse(params.get(Wire.COMMAND, Command.STATUS.wireName()));
    String collection = cloud.getCollectionName();
    switch (command) {
      case START -> start(req, rsp, collection);
      case STATUS -> status(rsp, collection);
      case ABORT -> rsp.add("abortRequested", services.jobStore().requestAbort(collection));
      case TARGET_DESCRIBE -> SourceEndpoint.describe(core).forEach(rsp::add);
      case TARGET_RUN -> runPhase(core, params, collection);
      case TARGET_STATUS ->
          services
              .tasks()
              .status(
                  params.required().get(Wire.JOB), core.getName(), params.required().get(Wire.STEP))
              .forEach(rsp::add);
      case TARGET_ABORT -> services.tasks().abort(params.required().get(Wire.JOB));
      default -> sourceEndpoint.handle(command, core, params, rsp);
    }
  }

  private void start(SolrQueryRequest req, SolrQueryResponse rsp, String collection) {
    String handler = handlerPath(req);
    ReindexRequest request = ReindexRequest.parse(req.getParams(), handler, collection);
    JobRecord record =
        new JobRecord(
            UUID.randomUUID().toString(),
            collection,
            services.container().getZkController().getNodeName(),
            request);
    services.jobStore().claim(collection, record.id(), record.toMap());
    services.launch(record.id(), new Orchestrator(record, services, handler));
    rsp.add(Wire.JOB, record.id());
    rsp.add("status", record.toMap());
  }

  private void status(SolrQueryResponse rsp, String collection) {
    rsp.add(
        "status",
        services
            .jobStore()
            .load(collection)
            .<Object>map(record -> record)
            .orElse(Map.of("state", "IDLE")));
  }

  private void runPhase(SolrCore core, SolrParams params, String collection) {
    PhaseSpec spec = PhaseSpec.fromJson(params.required().get(Wire.SPEC), localDefaults());
    JobStore store = services.jobStore();
    services
        .tasks()
        .start(
            core.getName(),
            params.required().get(Wire.STEP),
            spec,
            services.source(spec.request().source()),
            () -> store.wanted(collection, spec.job()));
  }

  private SolrParams localDefaults() {
    return SolrParams.wrapDefaults(invariants, defaults);
  }

  private static String handlerPath(SolrQueryRequest req) {
    Object path = req.getContext().get("path");
    return path instanceof String value ? value : "/reindex";
  }

  @Override
  public String getDescription() {
    return "Fast, hermetic SolrCloud reindexing (reprocess and mirror)";
  }

  @Override
  public PermissionNameProvider.Name getPermissionName(AuthorizationContext request) {
    return PermissionNameProvider.Name.UPDATE_PERM;
  }
}
