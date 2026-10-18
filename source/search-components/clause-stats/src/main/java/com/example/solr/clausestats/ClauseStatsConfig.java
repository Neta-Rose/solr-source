/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.example.solr.clausestats;

import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;

/**
 * The parsed per-request configuration. Immutable.
 *
 * solrconfig.xml carries registration only; every knob here is a request parameter. That is
 * deliberate: the query generator emits the clauses, so anything that has to stay in sync with the
 * clause set belongs in the request rather than in a file that will drift away from it.
 */
public final class ClauseStatsConfig {

  /** Master switch. When absent, every {@code TapQuery} is an identity pass-through. */
  public static final String ENABLE = "clauseStats";

  public static final String COLLECT = "clauseStats.collect";
  public static final String TAGS = "clauseStats.tags";
  public static final String SAMPLE = "clauseStats.sample";
  public static final String EXACT = "clauseStats.exact";
  public static final String ROLLUP = "clauseStats.rollup";

  private final CollectMode collect;
  private final TagSelector tags;
  private final float sample;
  private final int sampleThreshold;
  private final boolean exact;
  private final boolean rollup;

  private ClauseStatsConfig(
      CollectMode collect, TagSelector tags, float sample, boolean exact, boolean rollup) {
    this.collect = collect;
    this.tags = tags;
    this.sample = sample;
    this.sampleThreshold = Sampling.thresholdFor(sample);
    this.exact = exact;
    this.rollup = rollup;
  }

  /** Parses the request parameters, throwing {@link SolrException} (400) on anything malformed. */
  public static ClauseStatsConfig parse(SolrParams p) {
    CollectMode collect = CollectMode.parse(p.get(COLLECT, CollectMode.SCORE.wireName()));
    TagSelector tags = TagSelector.parse(p.get(TAGS));

    float sample = p.getFloat(SAMPLE, 1.0f);
    if (!(sample > 0.0f) || sample > 1.0f || Float.isNaN(sample)) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST,
          SAMPLE + " must be in (0,1], got: " + sample);
    }

    return new ClauseStatsConfig(
        collect, tags, sample, p.getBool(EXACT, true), p.getBool(ROLLUP, true));
  }

  /**
   * Copies the clauseStats parameters onto an outgoing shard request.
   *
   * The shards must instrument exactly what the coordinator was asked to instrument; forwarding
   * {@code tags} in particular is what keeps a shard from accumulating tags the merge will discard.
   * {@code q} and the clause local params carry the per-clause {@code collect} overrides along with
   * the query itself, so they need nothing here.
   */
  public static void forwardTo(ModifiableSolrParams shardParams, SolrParams original) {
    shardParams.set(ENABLE, "true");
    copy(shardParams, original, COLLECT);
    copy(shardParams, original, TAGS);
    copy(shardParams, original, SAMPLE);
    copy(shardParams, original, EXACT);
    copy(shardParams, original, ROLLUP);
  }

  private static void copy(ModifiableSolrParams to, SolrParams from, String name) {
    String v = from.get(name);
    if (v != null) {
      to.set(name, v);
    }
  }

  /** Applies a per-clause {@code collect} override, falling back to the request default. */
  public CollectMode resolve(CollectMode override) {
    return override != null ? override : collect;
  }

  public TagSelector tags() {
    return tags;
  }

  public float sample() {
    return sample;
  }

  /** Sampling threshold out of {@link Sampling#SCALE}; {@code SCALE} itself means "tap all". */
  public int sampleThreshold() {
    return sampleThreshold;
  }

  public boolean sampling() {
    return sampleThreshold != Sampling.SCALE;
  }

  public boolean exact() {
    return exact;
  }

  public boolean rollup() {
    return rollup;
  }
}
