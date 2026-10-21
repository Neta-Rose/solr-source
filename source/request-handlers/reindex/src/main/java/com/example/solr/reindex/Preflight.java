package com.example.solr.reindex;

import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.core.SolrCore;
import org.apache.solr.update.processor.DistributedUpdateProcessorFactory;
import org.apache.solr.update.processor.NoOpDistributingUpdateProcessorFactory;
import org.apache.solr.update.processor.UpdateRequestProcessorChain;

final class Preflight {

  private Preflight() {}

  static void check(SolrCore core, ReindexRequest request) {
    if (request.mode() == Mode.MIRROR) {
      return;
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
