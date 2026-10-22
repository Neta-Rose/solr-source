package com.example.solr.reindex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.function.Function;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.CharsRefBuilder;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.search.SolrIndexSearcher;

final class IdPages {

  private IdPages() {}

  static Page read(
      SolrIndexSearcher searcher,
      Function<LeafReaderContext, Bits> accepted,
      Optional<String> after,
      int max)
      throws IOException {
    SchemaField key = searcher.getSchema().getUniqueKeyField();
    Optional<BytesRef> start = after.map(id -> searcher.getSchema().indexableUniqueKey(id));
    PriorityQueue<Cursor> queue = new PriorityQueue<>(Comparator.comparing(Cursor::term));
    for (LeafReaderContext leaf : searcher.getRawReader().leaves()) {
      Terms terms = leaf.reader().terms(key.getName());
      if (terms != null) {
        Cursor cursor = new Cursor(leaf, terms.iterator(), accepted.apply(leaf));
        if (cursor.seek(start)) {
          queue.add(cursor);
        }
      }
    }
    List<Hit> hits = new ArrayList<>(Math.min(max, 1 << 16));
    CharsRefBuilder chars = new CharsRefBuilder();
    while (!queue.isEmpty() && hits.size() < max) {
      Cursor head = queue.poll();
      hits.add(
          new Hit(
              key.getType().indexedToReadable(head.term(), chars).toString(), head.leaf, head.doc));
      if (head.advance()) {
        queue.add(head);
      }
    }
    boolean exhausted = queue.isEmpty();
    List<IdVersion> page = withVersions(hits);
    return new Page(
        page,
        hits.stream().map(hit -> hit.leaf().docBase + hit.doc()).toList(),
        exhausted || page.isEmpty() ? Optional.empty() : Optional.of(page.getLast().id()));
  }

  private static List<IdVersion> withVersions(List<Hit> hits) throws IOException {
    long[] versions = new long[hits.size()];
    Integer[] order = new Integer[hits.size()];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    java.util.Arrays.sort(
        order,
        Comparator.<Integer>comparingInt(i -> hits.get(i).leaf().ord)
            .thenComparingInt(i -> hits.get(i).doc()));
    LeafReaderContext current = null;
    NumericDocValues values = null;
    for (int index : order) {
      Hit hit = hits.get(index);
      if (hit.leaf() != current) {
        current = hit.leaf();
        values = current.reader().getNumericDocValues(CommonParams.VERSION_FIELD);
      }
      versions[index] = values != null && values.advanceExact(hit.doc()) ? values.longValue() : 0L;
    }
    List<IdVersion> page = new ArrayList<>(hits.size());
    for (int i = 0; i < hits.size(); i++) {
      page.add(new IdVersion(hits.get(i).id(), versions[i]));
    }
    return page;
  }

  record Page(List<IdVersion> ids, List<Integer> docs, Optional<String> next) {

    Page(List<IdVersion> ids, Optional<String> next) {
      this(ids, List.of(), next);
    }
  }

  private record Hit(String id, LeafReaderContext leaf, int doc) {}

  private static final class Cursor {
    private final LeafReaderContext leaf;
    private final TermsEnum terms;
    private final Bits accepted;
    private PostingsEnum postings;
    private BytesRef term;
    private int doc;

    Cursor(LeafReaderContext leaf, TermsEnum terms, Bits accepted) {
      this.leaf = leaf;
      this.terms = terms;
      this.accepted = accepted;
    }

    BytesRef term() {
      return term;
    }

    boolean seek(Optional<BytesRef> after) throws IOException {
      if (after.isEmpty()) {
        return advance();
      }
      TermsEnum.SeekStatus status = terms.seekCeil(after.get());
      if (status == TermsEnum.SeekStatus.END) {
        return false;
      }
      if (status == TermsEnum.SeekStatus.FOUND) {
        return advance();
      }
      term = terms.term();
      return acceptCurrent() || advance();
    }

    boolean advance() throws IOException {
      for (term = terms.next(); term != null; term = terms.next()) {
        if (acceptCurrent()) {
          return true;
        }
      }
      return false;
    }

    private boolean acceptCurrent() throws IOException {
      postings = terms.postings(postings, PostingsEnum.NONE);
      for (int d = postings.nextDoc(); d != DocIdSetIterator.NO_MORE_DOCS; d = postings.nextDoc()) {
        if (accepted.get(d)) {
          doc = d;
          return true;
        }
      }
      return false;
    }
  }
}
