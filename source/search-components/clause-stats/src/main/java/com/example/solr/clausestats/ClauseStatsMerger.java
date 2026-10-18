package com.example.solr.clausestats;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.util.NamedList;

/** Collects shard payloads on the coordinator and renders the merged report. */
final class ClauseStatsMerger {

  private final ClauseStatsParams params;
  private final boolean globalStats;
  private final Set<String> seen = new HashSet<>();
  private final Map<String, ShardStats> shards = new LinkedHashMap<>();

  ClauseStatsMerger(ClauseStatsParams params, boolean globalStats) {
    this.params = params;
    this.globalStats = globalStats;
  }

  void accept(String shard, Object payload) {
    if (!seen.add(shard)) {
      throw new SolrException(
          SolrException.ErrorCode.SERVER_ERROR,
          "clauseStats received two responses from shard " + shard);
    }
    ShardStatsCodec.decode(payload).ifPresent(stats -> shards.put(shard, stats));
  }

  NamedList<Object> report() {
    ShardStats merged = shards.values().stream().reduce(ShardStats.EMPTY, ShardStats::merge);
    return ClauseStatsReport.render(params, merged, shards.size(), globalStats);
  }
}
