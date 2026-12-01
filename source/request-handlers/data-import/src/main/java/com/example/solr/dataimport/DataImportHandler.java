package com.example.solr.dataimport;

import com.example.solr.dataimport.document.DocumentConverter;
import com.example.solr.dataimport.job.ImportJob;
import com.example.solr.dataimport.job.ImportParams;
import com.example.solr.dataimport.job.ImportProgress;
import com.example.solr.dataimport.job.ImportRequest;
import com.example.solr.dataimport.job.ImportRequest.ImportSettings;
import com.example.solr.dataimport.job.ImportRequest.ParquetSpec;
import com.example.solr.dataimport.job.ImportRequest.SolrSpec;
import com.example.solr.dataimport.source.DocumentSource;
import com.example.solr.dataimport.source.SolrSource;
import com.example.solr.dataimport.source.parquet.DuckDb;
import com.example.solr.dataimport.source.parquet.ExportRuns;
import com.example.solr.dataimport.source.parquet.ParquetSource;
import com.example.solr.dataimport.target.DocumentTarget;
import com.example.solr.dataimport.target.SolrTarget;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.core.CloseHook;
import org.apache.solr.core.SolrCore;
import org.apache.solr.handler.RequestHandlerBase;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.security.AuthorizationContext;
import org.apache.solr.security.PermissionNameProvider;
import org.apache.solr.util.plugin.SolrCoreAware;

/**
 * A multi-threaded replacement for Solr's removed DataImportHandler that keeps its commands and
 * status shape. Fills this core's collection from a Solr core or from Parquet files.
 */
public final class DataImportHandler extends RequestHandlerBase
    implements SolrCoreAware, PermissionNameProvider {

  static final String STATUS = "status";
  static final String IMPORT_RESPONSE = "importResponse";
  static final String STATUS_MESSAGES = "statusMessages";
  static final String PROGRESS = "progress";
  static final String FAILED = "failed";
  static final String RESOLVED_PARQUET = "parquet";
  static final String FAILURE_ID = "id";
  static final String FAILURE_REASON = "reason";
  static final String IDLE = "idle";
  static final String BUSY = "busy";
  static final String STILL_RUNNING = "A command is still running...";
  private static final String THREAD_PREFIX = "data-import-";

  private final AtomicReference<ImportJob> current = new AtomicReference<>();

  @Override
  public void inform(SolrCore core) {
    List<String> duckdbInit = ImportRequest.duckdbInit(defaults);
    if (!duckdbInit.isEmpty()) {
      DuckDb.warmUpInBackground(duckdbInit);
    }
    core.addCloseHook(
        new CloseHook() {
          @Override
          public void preClose(SolrCore closing) {
            Optional.ofNullable(current.get()).ifPresent(ImportJob::abort);
          }
        });
  }

  @Override
  public void handleRequestBody(SolrQueryRequest req, SolrQueryResponse rsp)
      throws InterruptedException {
    switch (Command.of(req.getParams().get(ImportParams.COMMAND))) {
      case FULL_IMPORT, DELTA_IMPORT ->
          start(req.getCore(), ImportRequest.of(req.getParams()), rsp);
      case ABORT -> Optional.ofNullable(current.get()).ifPresent(ImportJob::abort);
      case STATUS -> {}
      case FAILED -> rsp.add(FAILED, failures());
      case RESOLVE -> rsp.add(RESOLVED_PARQUET, resolve(ImportRequest.of(req.getParams())));
    }
    writeStatus(rsp);
  }

  @Override
  public String getDescription() {
    return "Multi-threaded, DIH-compatible import from Solr or Parquet";
  }

  @Override
  public Name getPermissionName(AuthorizationContext request) {
    return Command.of(request.getParams().get(ImportParams.COMMAND)).readOnly()
        ? Name.READ_PERM
        : Name.UPDATE_PERM;
  }

  private void start(SolrCore core, ImportRequest request, SolrQueryResponse rsp) {
    ImportJob running = current.get();
    if (running != null && running.progress().running()) {
      rsp.add(IMPORT_RESPONSE, STILL_RUNNING);
      return;
    }
    ImportJob job = newJob(core, request);
    if (!current.compareAndSet(running, job)) {
      rsp.add(IMPORT_RESPONSE, STILL_RUNNING);
      return;
    }
    Thread thread = new Thread(job, THREAD_PREFIX + core.getName());
    thread.setDaemon(true);
    thread.start();
  }

  private static ImportJob newJob(SolrCore core, ImportRequest request) {
    String collection = core.getCoreDescriptor().getCollectionName();
    if (collection == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "The data import needs SolrCloud");
    }
    IndexSchema schema = core.getLatestSchema();
    String uniqueKey = schema.getUniqueKeyField().getName();
    ImportSettings settings = request.settings();
    ImportProgress progress = new ImportProgress();
    DocumentConverter converter = DocumentConverter.forTarget(schema);
    DocumentSource source;
    if (request.source() instanceof ParquetSpec parquet) {
      source = new ParquetSource(parquet, settings, converter, uniqueKey);
    } else {
      boolean nested = schema.getFieldOrNull(IndexSchema.NEST_PATH_FIELD_NAME) != null;
      source = new SolrSource((SolrSpec) request.source(), settings, converter, uniqueKey, nested);
    }
    DocumentTarget target =
        new SolrTarget(
            core.getCoreContainer().getZkController().getSolrClient(),
            collection,
            uniqueKey,
            settings.mode(),
            settings.retries(),
            progress);
    return new ImportJob(settings, source, target, progress);
  }

  private static String resolve(ImportRequest request) throws InterruptedException {
    if (!(request.source() instanceof ParquetSpec parquet)) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "resolve needs a parquet glob");
    }
    return ExportRuns.resolve(
        parquet.glob(), new DuckDb(parquet.duckdbInit(), request.settings().retries()));
  }

  private void writeStatus(SolrQueryResponse rsp) {
    ImportJob job = current.get();
    if (job == null) {
      rsp.add(STATUS, IDLE);
      rsp.add(IMPORT_RESPONSE, "");
      return;
    }
    ImportProgress progress = job.progress();
    rsp.add(STATUS, progress.running() ? BUSY : IDLE);
    rsp.add(IMPORT_RESPONSE, progress.summary());
    rsp.add(STATUS_MESSAGES, progress.dihStatusMessages());
    rsp.add(PROGRESS, progress.progress());
  }

  private List<Map<String, Object>> failures() {
    return Optional.ofNullable(current.get())
        .map(job -> job.progress().failures())
        .orElse(List.of())
        .stream()
        .map(
            failure -> {
              Map<String, Object> entry = new LinkedHashMap<>();
              entry.put(FAILURE_ID, failure.id());
              entry.put(FAILURE_REASON, failure.reason());
              return entry;
            })
        .toList();
  }
}
