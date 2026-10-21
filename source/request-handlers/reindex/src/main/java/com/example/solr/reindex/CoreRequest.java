package com.example.solr.reindex;

import java.util.concurrent.Callable;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrQueryRequestBase;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.search.SolrIndexSearcher;

final class CoreRequest extends SolrQueryRequestBase {

  private final SolrIndexSearcher pinned;

  CoreRequest(SolrCore core, SolrParams params) {
    this(core, params, null);
  }

  CoreRequest(SolrCore core, SolrParams params, SolrIndexSearcher pinned) {
    super(core, params);
    this.pinned = pinned;
  }

  @Override
  public SolrIndexSearcher getSearcher() {
    return pinned != null ? pinned : super.getSearcher();
  }

  <T> T call(Callable<T> work) {
    SolrRequestInfo info = new SolrRequestInfo(this, new SolrQueryResponse());
    info.setUseServerToken(true);
    SolrRequestInfo.setRequestInfo(info);
    try {
      return work.call();
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new SolrException(ErrorCode.SERVER_ERROR, e.getMessage(), e);
    } finally {
      SolrRequestInfo.clearRequestInfo();
    }
  }
}
