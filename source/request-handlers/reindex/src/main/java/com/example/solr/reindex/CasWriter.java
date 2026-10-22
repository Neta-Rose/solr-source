package com.example.solr.reindex;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongPredicate;
import java.util.function.ObjLongConsumer;
import java.util.function.Predicate;
import org.apache.lucene.util.BytesRef;
import org.apache.solr.cloud.CloudDescriptor;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.UpdateParams;
import org.apache.solr.common.util.SimpleOrderedMap;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.schema.CopyField;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.update.AddUpdateCommand;
import org.apache.solr.update.CommitUpdateCommand;
import org.apache.solr.update.DeleteUpdateCommand;
import org.apache.solr.update.UpdateLog;
import org.apache.solr.update.processor.UpdateRequestProcessor;
import org.apache.solr.update.processor.UpdateRequestProcessorChain;

final class CasWriter {

  private final SolrCore core;
  private final Optional<String> chainName;
  private final Set<String> skipFields;
  private final UpdateLog updateLog;

  CasWriter(SolrCore core, Optional<String> chainName, List<String> skipFields) {
    this.core = core;
    this.chainName = chainName;
    this.skipFields = Set.copyOf(skipFields);
    this.updateLog = core.getUpdateHandler().getUpdateLog();
    if (updateLog == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Target core needs an update log");
    }
  }

  long mark() {
    return updateLog.getVersionInfo().getNewClock();
  }

  void commitLocally() throws IOException {
    try (CoreRequest request = new CoreRequest(core, new ModifiableSolrParams())) {
      core.getUpdateHandler().commit(new CommitUpdateCommand(request, false));
    }
  }

  Optional<Long> currentVersion(String id) {
    return Optional.ofNullable(updateLog.lookupVersion(indexed(id)));
  }

  Outcome upsertExact(List<StoredDocuments.Versioned> documents) throws IOException {
    return withProcessor(
        (request, processor) -> {
          Outcome outcome = Outcome.NONE;
          for (StoredDocuments.Versioned entry : documents) {
            outcome =
                outcome.plus(
                    Outcome.of(add(request, processor, entry.document(), entry.version())));
          }
          return outcome;
        });
  }

  Outcome upsertSince(
      List<SolrInputDocument> documents,
      long mark,
      Predicate<String> existedAtMark,
      ObjLongConsumer<String> witness)
      throws IOException {
    String key = core.getLatestSchema().getUniqueKeyField().getName();
    return withProcessor(
        (request, processor) -> {
          Outcome outcome = Outcome.NONE;
          for (SolrInputDocument document : documents) {
            String id = document.getFieldValue(key).toString();
            Long current = updateLog.lookupVersion(indexed(id));
            boolean absent = current == null || current < 0;
            long assigned =
                (current != null && Math.abs(current) > mark) || (absent && existedAtMark.test(id))
                    ? CopyLedger.SEEN
                    : add(request, processor, document, absent ? -1L : current);
            witness.accept(id, assigned);
            outcome = outcome.plus(Outcome.of(assigned));
          }
          return outcome;
        });
  }

  Outcome delete(List<IdVersion> expected, LongPredicate permitted) throws IOException {
    return withProcessor(
        (request, processor) -> {
          long deleted = 0;
          long skipped = 0;
          for (IdVersion entry : expected) {
            if (entry.version() <= 0 || !permitted.test(entry.version())) {
              skipped++;
              continue;
            }
            DeleteUpdateCommand command = new DeleteUpdateCommand(request);
            command.setId(entry.id());
            command.setVersion(entry.version());
            try {
              processor.processDelete(command);
              deleted++;
            } catch (SolrException e) {
              if (e.code() != ErrorCode.CONFLICT.code) {
                throw e;
              }
              skipped++;
            }
          }
          return new Outcome(deleted, skipped);
        });
  }

  private long add(
      SolrQueryRequest request,
      UpdateRequestProcessor processor,
      SolrInputDocument document,
      long expectedVersion)
      throws IOException {
    prepare(document);
    document.setField(CommonParams.VERSION_FIELD, expectedVersion);
    AddUpdateCommand command = new AddUpdateCommand(request);
    command.solrDoc = document;
    command.overwrite = expectedVersion >= 0;
    processor.processAdd(command);
    return command.getVersion();
  }

  private void prepare(SolrInputDocument document) {
    IndexSchema schema = core.getLatestSchema();
    Set<String> derived = new HashSet<>(skipFields);
    for (String field : document.getFieldNames()) {
      for (CopyField copy : schema.getCopyFieldsList(field)) {
        derived.add(copy.getDestination().getName());
      }
    }
    derived.forEach(document::removeField);
  }

  private Outcome withProcessor(Work work) throws IOException {
    requireLeadership();
    ModifiableSolrParams params = new ModifiableSolrParams();
    chainName.ifPresent(name -> params.set(UpdateParams.UPDATE_CHAIN, name));
    params.set(CommonParams.FAIL_ON_VERSION_CONFLICTS, false);
    UpdateRequestProcessorChain chain = core.getUpdateProcessingChain(chainName.orElse(null));
    try (CoreRequest request = new CoreRequest(core, params)) {
      SolrQueryResponse response = new SolrQueryResponse();
      response.addResponseHeader(new SimpleOrderedMap<>());
      SolrRequestInfo info = new SolrRequestInfo(request, response);
      info.setUseServerToken(true);
      SolrRequestInfo.setRequestInfo(info);
      try {
        UpdateRequestProcessor processor = chain.createProcessor(request, response);
        try {
          Outcome outcome = work.run(request, processor);
          processor.finish();
          if (response.getException() != null) {
            throw new IOException("Update chain reported a failure", response.getException());
          }
          return outcome;
        } finally {
          processor.close();
        }
      } finally {
        SolrRequestInfo.clearRequestInfo();
      }
    }
  }

  private void requireLeadership() {
    CloudDescriptor cloud = core.getCoreDescriptor().getCloudDescriptor();
    if (cloud != null && !cloud.isLeader()) {
      throw new SolrException(
          ErrorCode.SERVICE_UNAVAILABLE,
          core.getName() + " is no longer the shard leader; the job must be restarted");
    }
  }

  private BytesRef indexed(String id) {
    return core.getLatestSchema().indexableUniqueKey(id);
  }

  @FunctionalInterface
  private interface Work {
    Outcome run(SolrQueryRequest request, UpdateRequestProcessor processor) throws IOException;
  }

  record Outcome(long applied, long skipped) {

    static final Outcome NONE = new Outcome(0, 0);
    static final Outcome WRITTEN = new Outcome(1, 0);
    static final Outcome SKIPPED = new Outcome(0, 1);

    static Outcome of(long assignedVersion) {
      return assignedVersion == CopyLedger.SEEN ? SKIPPED : WRITTEN;
    }

    Outcome plus(Outcome other) {
      return new Outcome(applied + other.applied, skipped + other.skipped);
    }
  }
}
