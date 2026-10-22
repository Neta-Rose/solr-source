package com.example.solr.reindex;

import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.core.SolrCore;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.schema.StrField;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.update.processor.DistributedUpdateProcessorFactory;
import org.apache.solr.update.processor.NoOpDistributingUpdateProcessorFactory;
import org.apache.solr.update.processor.UpdateRequestProcessorChain;
import org.apache.solr.util.RefCounted;

final class Preflight {

  private Preflight() {}

  static void check(SolrCore core, ReindexRequest request) {
    SchemaField version = core.getLatestSchema().getFieldOrNull(CommonParams.VERSION_FIELD);
    if (version == null || !version.hasDocValues()) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "The target _version_ field needs docValues");
    }
    if (!(core.getLatestSchema().getUniqueKeyField().getType() instanceof StrField)) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "The target uniqueKey must be a string field");
    }
    if (request.mode() == Mode.MIRROR) {
      return;
    }
    if (request.mode() == Mode.REPAIR) {
      RefCounted<SolrIndexSearcher> searcher = core.getSearcher();
      try (CoreRequest parser = new CoreRequest(core, new ModifiableSolrParams(), searcher.get())) {
        parser.call(
            () ->
                Digester.of(
                    searcher.get(),
                    request.comparison()::compares,
                    request.comparison().newer(),
                    parser));
      } finally {
        searcher.decref();
      }
    }
    UpdateRequestProcessorChain chain = core.getUpdateProcessingChain(request.chain().orElse(null));
    if (chain == null) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST, "Unknown update chain '" + request.chain().orElse("") + "'");
    }
    boolean bypassesDistribution =
        chain.getProcessors().stream()
            .anyMatch(factory -> factory instanceof NoOpDistributingUpdateProcessorFactory);
    boolean distributes =
        chain.getProcessors().stream()
            .anyMatch(factory -> factory instanceof DistributedUpdateProcessorFactory);
    if (bypassesDistribution || !distributes) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          "The update chain must distribute updates so versions and replicas stay consistent");
    }
  }
}
