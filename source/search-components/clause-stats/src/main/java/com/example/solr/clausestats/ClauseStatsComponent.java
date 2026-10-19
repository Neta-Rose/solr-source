package com.example.solr.clausestats;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.apache.lucene.search.Query;
import org.apache.solr.common.params.ShardParams;
import org.apache.solr.core.PluginInfo;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.handler.component.SearchComponent;
import org.apache.solr.handler.component.ShardRequest;
import org.apache.solr.handler.component.ShardResponse;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.search.stats.LocalStatsCache;
import org.apache.solr.search.stats.StatsCache;

/** Wires clause statistics into the request lifecycle. Register as a {@code last-component}. */
public final class ClauseStatsComponent extends SearchComponent {

  public static final String NAME = "clauseStats";

  private static final String SECTION = "clauseStats";
  private static final String MERGER_KEY = ClauseStatsMerger.class.getName();

  @Override
  public void prepare(ResponseBuilder rb) {
    if (!ClauseStatsParams.enabled(rb.req.getParams())) {
      return;
    }
    ClauseStatsParams params = ClauseStatsParams.parse(rb.req.getParams());
    Optional<String> unsupported = RequestSupport.unsupportedReason(rb);
    boolean singlePass =
        unsupported.isEmpty()
            && params.exact()
            && RequestSupport.scoresEveryMatch(rb.getSortSpec());
    new ClauseStatsContext(params, unsupported, singlePass || !params.exact()).installOn(rb.req);
    if (singlePass) {
      List<Query> filters = new ArrayList<>(Optional.ofNullable(rb.getFilters()).orElse(List.of()));
      filters.add(ScoreEveryMatch.INSTANCE);
      rb.setFilters(filters);
    }
  }

  @Override
  public void process(ResponseBuilder rb) throws IOException {
    Optional<ClauseStatsContext> found = ClauseStatsContext.of(rb.req);
    if (found.isEmpty()) {
      return;
    }
    ClauseStatsContext context = found.get();
    if (context.needsStatsPass() && searchedHere(rb)) {
      context.startInstrumenting();
      context.matched(StatsPass.run(rb));
    }
    if (SolrQueryResponse.isPartialResults(rb.rsp.getResponseHeader())) {
      context.warn(Warnings.PARTIAL_RESULTS);
    }
    ShardStats stats = context.snapshot(context.matched().orElseGet(() -> matchedDocs(rb)));
    rb.rsp.add(
        SECTION,
        rb.req.getParams().getBool(ShardParams.IS_SHARD, false)
            ? ShardStatsCodec.encode(stats)
            : ClauseStatsReport.render(context.params(), stats, 1, true));
  }

  @Override
  public void modifyRequest(ResponseBuilder rb, SearchComponent who, ShardRequest sreq) {
    if (executesQuery(sreq) && ClauseStatsParams.enabled(rb.req.getParams())) {
      ClauseStatsParams.forward(rb.req.getParams(), sreq.params);
    }
  }

  @Override
  public void handleResponses(ResponseBuilder rb, ShardRequest sreq) {
    if (!executesQuery(sreq) || !ClauseStatsParams.enabled(rb.req.getParams())) {
      return;
    }
    ClauseStatsMerger merger = merger(rb);
    sreq.responses.stream()
        .filter(r -> r.getSolrResponse() != null && r.getSolrResponse().getResponse() != null)
        .forEach(r -> merger.accept(r.getShard(), payload(r)));
  }

  @Override
  public void finishStage(ResponseBuilder rb) {
    if (rb.getStage() == ResponseBuilder.STAGE_GET_FIELDS) {
      Optional.ofNullable((ClauseStatsMerger) rb.req.getContext().get(MERGER_KEY))
          .ifPresent(merger -> rb.rsp.add(SECTION, merger.report()));
    }
  }

  @Override
  public String getDescription() {
    return "Per-clause attribution statistics for {!tap}-tagged query clauses";
  }

  private static boolean searchedHere(ResponseBuilder rb) {
    int purpose =
        rb.req.getParams().getInt(ShardParams.SHARDS_PURPOSE, ShardRequest.PURPOSE_GET_TOP_IDS);
    return rb.getQuery() != null && (purpose & ShardRequest.PURPOSE_GET_TOP_IDS) != 0;
  }

  private static boolean executesQuery(ShardRequest sreq) {
    return (sreq.purpose & ShardRequest.PURPOSE_GET_TOP_IDS) != 0;
  }

  private static Object payload(ShardResponse response) {
    return response.getSolrResponse().getResponse().get(SECTION);
  }

  private static ClauseStatsMerger merger(ResponseBuilder rb) {
    return (ClauseStatsMerger)
        rb.req
            .getContext()
            .computeIfAbsent(
                MERGER_KEY,
                unused ->
                    new ClauseStatsMerger(
                        ClauseStatsParams.parse(rb.req.getParams()), hasGlobalStats(rb.req)));
  }

  private static long matchedDocs(ResponseBuilder rb) {
    if (rb.getResults() == null) {
      return rb.getNumberDocumentsFound();
    }
    if (rb.getResults().docList != null) {
      return rb.getResults().docList.matches();
    }
    return rb.getResults().docSet != null
        ? rb.getResults().docSet.size()
        : rb.getNumberDocumentsFound();
  }

  private static boolean hasGlobalStats(SolrQueryRequest req) {
    return Optional.ofNullable(req.getCore())
        .map(core -> core.getSolrConfig().getPluginInfo(StatsCache.class.getName()))
        .map((PluginInfo info) -> info.className)
        .filter(className -> !className.isEmpty())
        .filter(className -> !className.endsWith(LocalStatsCache.class.getSimpleName()))
        .isPresent();
  }
}
