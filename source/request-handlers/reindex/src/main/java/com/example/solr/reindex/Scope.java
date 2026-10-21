package com.example.solr.reindex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.Query;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.CharsRefBuilder;
import org.apache.lucene.util.FixedBitSet;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.CompositeIdRouter;
import org.apache.solr.common.cloud.DocRouter;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.search.DocIterator;
import org.apache.solr.search.DocSet;
import org.apache.solr.search.QParser;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.search.SyntaxError;

final class Scope {

  private static final CompositeIdRouter ROUTER = new CompositeIdRouter();

  private final FixedBitSet docs;
  private final long count;

  private Scope(FixedBitSet docs) {
    this.docs = docs;
    this.count = docs.cardinality();
  }

  static Scope compute(SolrIndexSearcher searcher, ScopeSpec spec, SolrQueryRequest parser)
      throws IOException {
    IndexSchema schema = searcher.getSchema();
    FixedBitSet matching = toBits(searcher.getDocSet(queries(spec, parser)), searcher.maxDoc());
    FixedBitSet routed =
        spec.range().isPresent()
            ? restrictToRange(
                searcher,
                matching,
                routeField(schema, spec.routeField()),
                DocRouter.DEFAULT.fromString(spec.range().get()))
            : matching;
    return new Scope(hasBlocks(searcher) ? expandToBlocks(searcher, routed) : routed);
  }

  static boolean hasBlocks(SolrIndexSearcher searcher) throws IOException {
    if (!searcher.getSchema().isUsableForChildDocs()) {
      return false;
    }
    for (LeafReaderContext leaf : searcher.getRawReader().leaves()) {
      Terms nestPaths = leaf.reader().terms(IndexSchema.NEST_PATH_FIELD_NAME);
      Terms roots = leaf.reader().terms(IndexSchema.ROOT_FIELD_NAME);
      if ((nestPaths != null && nestPaths.getDocCount() > 0)
          || (roots != null && roots.size() >= 0 && roots.getDocCount() > roots.size())) {
        return true;
      }
    }
    return false;
  }

  long count() {
    return count;
  }

  int maxDoc() {
    return docs.length();
  }

  boolean contains(int globalDoc) {
    return docs.get(globalDoc);
  }

  int nextDoc(int fromInclusive) {
    return fromInclusive >= docs.length()
        ? DocIdSetIterator.NO_MORE_DOCS
        : docs.nextSetBit(fromInclusive);
  }

  long countIn(int fromInclusive, int toExclusive) {
    long n = 0;
    for (int doc = nextDoc(fromInclusive); doc < toExclusive; doc = nextDoc(doc + 1)) {
      n++;
    }
    return n;
  }

  Bits leafBits(LeafReaderContext leaf) {
    int base = leaf.docBase;
    int length = leaf.reader().maxDoc();
    return new Bits() {
      @Override
      public boolean get(int index) {
        return docs.get(base + index);
      }

      @Override
      public int length() {
        return length;
      }
    };
  }

  long[] leafWords(LeafReaderContext leaf) {
    FixedBitSet slice = new FixedBitSet(leaf.reader().maxDoc());
    for (int doc = nextDoc(leaf.docBase);
        doc < leaf.docBase + leaf.reader().maxDoc();
        doc = nextDoc(doc + 1)) {
      slice.set(doc - leaf.docBase);
    }
    return slice.getBits();
  }

  List<DocRange> slices(int requested) {
    long perSlice = Math.max(1, (count + requested - 1) / requested);
    List<DocRange> slices = new ArrayList<>();
    int start = 0;
    long seen = 0;
    for (int doc = nextDoc(0); doc != DocIdSetIterator.NO_MORE_DOCS; doc = nextDoc(doc + 1)) {
      if (seen > 0 && seen % perSlice == 0) {
        slices.add(new DocRange(start, doc));
        start = doc;
      }
      seen++;
    }
    if (seen > 0) {
      slices.add(new DocRange(start, docs.length()));
    }
    return slices;
  }

  static SchemaField routeField(IndexSchema schema, java.util.Optional<String> configured) {
    return configured
        .map(schema::getField)
        .orElseGet(
            () ->
                schema.isUsableForChildDocs()
                    ? schema.getField(IndexSchema.ROOT_FIELD_NAME)
                    : schema.getUniqueKeyField());
  }

  static int hash(String routeValue) {
    return ROUTER.sliceHash(routeValue, null, null, null);
  }

  private static List<Query> queries(ScopeSpec spec, SolrQueryRequest parser) {
    return Stream.concat(Stream.of(spec.query()), spec.filters().stream())
        .map(text -> parse(text, parser))
        .toList();
  }

  private static Query parse(String text, SolrQueryRequest parser) {
    try {
      return QParser.getParser(text, parser).getQuery();
    } catch (SyntaxError e) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Invalid query '" + text + "'", e);
    }
  }

  private static FixedBitSet toBits(DocSet set, int maxDoc) {
    FixedBitSet bits = new FixedBitSet(maxDoc);
    DocIterator iterator = set.iterator();
    while (iterator.hasNext()) {
      bits.set(iterator.nextDoc());
    }
    return bits;
  }

  private static FixedBitSet restrictToRange(
      SolrIndexSearcher searcher, FixedBitSet matching, SchemaField field, DocRouter.Range range)
      throws IOException {
    FixedBitSet kept = new FixedBitSet(matching.length());
    forEachTerm(
        searcher,
        field,
        (leaf, value, postings) -> {
          if (range.includes(hash(value))) {
            for (int doc = postings.nextDoc();
                doc != DocIdSetIterator.NO_MORE_DOCS;
                doc = postings.nextDoc()) {
              if (matching.get(leaf.docBase + doc)) {
                kept.set(leaf.docBase + doc);
              }
            }
          }
        });
    return kept;
  }

  private static FixedBitSet expandToBlocks(SolrIndexSearcher searcher, FixedBitSet selected)
      throws IOException {
    FixedBitSet expanded = new FixedBitSet(selected.length());
    SchemaField root = searcher.getSchema().getField(IndexSchema.ROOT_FIELD_NAME);
    int[] block = new int[16];
    forEachTerm(
        searcher,
        root,
        new TermVisitor() {
          private int[] members = block;

          @Override
          public void visit(LeafReaderContext leaf, String value, PostingsEnum postings)
              throws IOException {
            Bits live = leaf.reader().getLiveDocs();
            int size = 0;
            boolean any = false;
            for (int doc = postings.nextDoc();
                doc != DocIdSetIterator.NO_MORE_DOCS;
                doc = postings.nextDoc()) {
              if (live == null || live.get(doc)) {
                if (size == members.length) {
                  members = java.util.Arrays.copyOf(members, size * 2);
                }
                members[size++] = leaf.docBase + doc;
                any |= selected.get(leaf.docBase + doc);
              }
            }
            if (any) {
              for (int i = 0; i < size; i++) {
                expanded.set(members[i]);
              }
            }
          }
        });
    return expanded;
  }

  private static void forEachTerm(
      SolrIndexSearcher searcher, SchemaField field, TermVisitor visitor) throws IOException {
    CharsRefBuilder chars = new CharsRefBuilder();
    for (LeafReaderContext leaf : searcher.getRawReader().leaves()) {
      Terms terms = leaf.reader().terms(field.getName());
      if (terms == null) {
        continue;
      }
      TermsEnum termsEnum = terms.iterator();
      PostingsEnum postings = null;
      for (BytesRef term = termsEnum.next(); term != null; term = termsEnum.next()) {
        String value = field.getType().indexedToReadable(term, chars).toString();
        postings = termsEnum.postings(postings, PostingsEnum.NONE);
        visitor.visit(leaf, value, postings);
      }
    }
  }

  @FunctionalInterface
  private interface TermVisitor {
    void visit(LeafReaderContext leaf, String value, PostingsEnum postings) throws IOException;
  }

  record DocRange(int from, int to) {}
}
