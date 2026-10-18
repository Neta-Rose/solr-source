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

import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Weight;
import org.apache.solr.common.SolrException;

import java.io.IOException;
import java.util.Objects;

/**
 * An attribution-tagging wrapper around an inner query.
 *
 * <p><b>Immutable, and holds no reference to the accumulator.</b> Solr and Lucene cache, dedupe and
 * share {@link Query} instances across requests; mutable state here would corrupt those caches and
 * leak one request's counters into another. The accumulator is resolved in {@link #createWeight},
 * which runs once per execution on the request thread, and lives only on the resulting
 * {@link TapWeight}.
 */
public final class TapQuery extends Query {

  private final Query in;
  private final String tag;
  private final CollectMode override;

  /**
   * @param override per-clause {@code collect}, or null to inherit the request default
   */
  public TapQuery(Query in, String tag, CollectMode override) {
    this.in = Objects.requireNonNull(in);
    this.tag = Objects.requireNonNull(tag);
    this.override = override;
  }

  public String getTag() {
    return tag;
  }

  @Override
  public Weight createWeight(IndexSearcher searcher, ScoreMode mode, float boost)
      throws IOException {
    Weight inner = in.createWeight(searcher, mode, boost);

    ClauseStats stats = ClauseStats.current();
    if (stats == null || !stats.selects(tag)) {
      // Identity pass-through: the inner Weight itself, not a no-op wrapper. This is what makes the
      // feature cost exactly nothing when it is off, and it is asserted with assertSame.
      return inner;
    }

    if (!mode.needsScores()) {
      // An fq, or a filter() clause: score() is never called, so there is nothing to tap. We do not
      // fall back to counting via iterator(). Tapping score() counts documents in the result set to
      // which this clause contributed; tapping iterator() counts documents the clause's iterator was
      // positioned on, which under a conjunction includes documents the overall query rejected and
      // varies with the parent's skipping strategy. Those are different numbers, and returning the
      // second under the first one's name is the failure mode this whole design exists to prevent.
      stats.warn("tag_in_non_scoring_context:" + tag);
      return inner;
    }

    if (stats.config().exact() && !mode.isExhaustive()) {
      // Belt to prepare()'s braces. Under a pruning score mode block-max WAND skips whole clauses
      // for documents that cannot reach the top-k; those documents still match, their clauses just
      // never get scored. Counts would come back low by an amount that correlates with clause boost,
      // so it would look like a genuine finding rather than a bug. Fail loudly instead.
      throw new SolrException(
          SolrException.ErrorCode.SERVER_ERROR,
          "clauseStats.exact=true but the query is executing with a pruning score mode ("
              + mode
              + "); counts would be silently low.");
    }

    CollectMode effective = stats.config().resolve(override);
    return new TapWeight(this, inner, stats.accumFor(tag, effective), effective,
        stats.config());
  }

  @Override
  public Query rewrite(IndexSearcher searcher) throws IOException {
    Query rewritten = in.rewrite(searcher);
    return rewritten == in ? this : new TapQuery(rewritten, tag, override);
  }

  /**
   * Delegates without introducing a node of its own, so term extraction, highlighting and interval
   * queries behave exactly as if the wrapper were absent.
   */
  @Override
  public void visit(QueryVisitor visitor) {
    in.visit(visitor);
  }

  @Override
  public String toString(String field) {
    return "tap(" + tag + "," + in.toString(field) + ")";
  }

  /**
   * Tag and override participate in identity. Two identical inner queries under different tags are
   * different queries for cache purposes, which is intentional: they accumulate separately.
   */
  @Override
  public boolean equals(Object o) {
    if (!sameClassAs(o)) {
      return false;
    }
    TapQuery other = (TapQuery) o;
    return tag.equals(other.tag) && override == other.override && in.equals(other.in);
  }

  @Override
  public int hashCode() {
    return Objects.hash(classHash(), tag, override, in);
  }
}
