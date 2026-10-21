package com.example.solr.reindex;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.LongPredicate;
import org.apache.lucene.util.BytesRef;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.UpdateParams;
import org.apache.solr.common.util.SimpleOrderedMap;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.update.AddUpdateCommand;
import org.apache.solr.update.DeleteUpdateCommand;
import org.apache.solr.update.UpdateLog;
import org.apache.solr.update.processor.UpdateRequestProcessor;
import org.apache.solr.update.processor.UpdateRequestProcessorChain;

final class CasWriter {

  private final SolrCore core;
  private final Optional<String> chainName;
  private final UpdateLog updateLog;

  CasWriter(SolrCore core, Optional<String> chainName) {
    this.core = core;
    this.chainName = chainName;
    this.updateLog = core.getUpdateHandler().getUpdateLog();
    if (updateLog == null) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Target core needs an update log");
    }
  }

  long mark() {
    return updateLog.getVersionInfo().getNewClock();
  }

  Optional<Long> currentVersion(String id) {
    return Optional.ofNullable(updateLog.lookupVersion(indexed(id)));
  }

  Outcome upsert(List<SolrInputDocument> documents, long mark) throws IOException {
    IndexSchema schema = core.getLatestSchema();
    String key = schema.getUniqueKeyField().getName();
    return withProcessor(
        (request, processor) -> {
          long written = 0;
          long skipped = 0;
          for (SolrInputDocument document : documents) {
            Long current = updateLog.lookupVersion(indexed(document.getFieldValue(key).toString()));
            if (current != null && Math.abs(current) > mark) {
              skipped++;
              continue;
            }
            document.setField(
                CommonParams.VERSION_FIELD, current == null || current < 0 ? -1L : current);
            AddUpdateCommand command = new AddUpdateCommand(request);
            command.solrDoc = document;
            processor.processAdd(command);
            if (command.getVersion() == 0) {
              skipped++;
            } else {
              written++;
            }
          }
          return new Outcome(written, skipped);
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

  private Outcome withProcessor(Work work) throws IOException {
    ModifiableSolrParams params = new ModifiableSolrParams();
    chainName.ifPresent(name -> params.set(UpdateParams.UPDATE_CHAIN, name));
    params.set(CommonParams.FAIL_ON_VERSION_CONFLICTS, false);
    UpdateRequestProcessorChain chain = core.getUpdateProcessingChain(chainName.orElse(null));
    try (CoreRequest request = new CoreRequest(core, params)) {
      SolrQueryResponse response = new SolrQueryResponse();
      response.addResponseHeader(new SimpleOrderedMap<>());
      SolrRequestInfo.setRequestInfo(new SolrRequestInfo(request, response));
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

  private BytesRef indexed(String id) {
    return core.getLatestSchema().indexableUniqueKey(id);
  }

  @FunctionalInterface
  private interface Work {
    Outcome run(CoreRequest request, UpdateRequestProcessor processor) throws IOException;
  }

  record Outcome(long applied, long skipped) {

    static final Outcome NONE = new Outcome(0, 0);

    Outcome plus(Outcome other) {
      return new Outcome(applied + other.applied, skipped + other.skipped);
    }
  }
}
