package com.example.solr.namedhighlighting;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Scorer;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.TwoPhaseIterator;
import org.apache.lucene.search.Weight;

/**
 * Which named clauses match each returned document, as Elasticsearch's {@code matched_queries}: a
 * name is reported when one of its clauses, on its own, matches the document. Each clause gets one
 * non-scoring weight and, per segment that holds returned documents, one scorer that is advanced
 * through those documents in order. The cost grows with names times segments, never with the number
 * of documents the query matched, and nothing reads positions, offsets or stored values.
 */
final class MatchedNames {

  private MatchedNames() {}

  /** For each of {@code docIds}, in order, the names that match it, sorted; empty when none. */
  static List<List<String>> of(
      IndexSearcher searcher, SortedMap<String, Set<Query>> clauses, int[] docIds)
      throws IOException {
    List<List<String>> names = new ArrayList<>(Collections.nCopies(docIds.length, List.of()));
    if (docIds.length == 0 || clauses.isEmpty()) {
      return names;
    }
    int[] order = ascendingOrder(docIds);
    boolean[] matched = new boolean[docIds.length];
    for (Map.Entry<String, Set<Query>> clause : clauses.entrySet()) {
      Arrays.fill(matched, false);
      for (Query query : clause.getValue()) {
        mark(searcher, query, docIds, order, matched);
      }
      for (int i = 0; i < docIds.length; i++) {
        if (matched[i]) {
          if (names.get(i).isEmpty()) {
            names.set(i, new ArrayList<>(clauses.size()));
          }
          names.get(i).add(clause.getKey());
        }
      }
    }
    return names;
  }

  private static void mark(
      IndexSearcher searcher, Query query, int[] docIds, int[] order, boolean[] matched)
      throws IOException {
    Weight weight =
        searcher.createWeight(searcher.rewrite(query), ScoreMode.COMPLETE_NO_SCORES, 1f);
    List<LeafReaderContext> leaves = searcher.getIndexReader().leaves();
    for (int from = 0, to; from < order.length; from = to) {
      LeafReaderContext leaf = leaves.get(ReaderUtil.subIndex(docIds[order[from]], leaves));
      int leafEnd = leaf.docBase + leaf.reader().maxDoc();
      to = from + 1;
      while (to < order.length && docIds[order[to]] < leafEnd) {
        to++;
      }
      ScorerSupplier supplier = weight.scorerSupplier(leaf);
      if (supplier != null) {
        mark(supplier.get(to - from), leaf.docBase, docIds, order, from, to, matched);
      }
    }
  }

  private static void mark(
      Scorer scorer, int docBase, int[] docIds, int[] order, int from, int to, boolean[] matched)
      throws IOException {
    TwoPhaseIterator twoPhase = scorer.twoPhaseIterator();
    DocIdSetIterator approximation =
        twoPhase == null ? scorer.iterator() : twoPhase.approximation();
    for (int i = from; i < to; i++) {
      int doc = docIds[order[i]] - docBase;
      if (approximation.docID() < doc) {
        approximation.advance(doc);
      }
      if (approximation.docID() == doc && (twoPhase == null || twoPhase.matches())) {
        matched[order[i]] = true;
      }
    }
  }

  /** Indices of {@code docIds} by ascending document id. */
  private static int[] ascendingOrder(int[] docIds) {
    long[] keyed = new long[docIds.length];
    for (int i = 0; i < docIds.length; i++) {
      keyed[i] = (long) docIds[i] << 32 | i;
    }
    Arrays.sort(keyed);
    int[] order = new int[keyed.length];
    for (int i = 0; i < keyed.length; i++) {
      order[i] = (int) keyed[i];
    }
    return order;
  }
}
