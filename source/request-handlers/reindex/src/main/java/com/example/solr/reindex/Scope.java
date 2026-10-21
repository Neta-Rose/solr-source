package com.example.solr.reindex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.Query;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.CharsRef;
import org.apache.lucene.util.CharsRefBuilder;
import org.apache.lucene.util.FixedBitSet;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.CompositeIdRouter;
import org.apache.solr.common.cloud.DocRouter;
import org.apache.solr.common.util.Hash;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.schema.StrField;
import org.apache.solr.search.BitDocSet;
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

  static Scope compute(
      SolrIndexSearcher searcher,
      ScopeSpec spec,
      SolrQueryRequest parser,
      Map<String, FixedBitSet> rangeCache)
      throws IOException {
    FixedBitSet selected = toBits(searcher.getDocSet(queries(spec, parser)), searcher.maxDoc());
    if (spec.range().isPresent()) {
      SchemaField field = routeField(searcher.getSchema(), spec.routeField());
      String key = spec.range().get() + '|' + field.getName();
      FixedBitSet routed = rangeCache.get(key);
      if (routed == null) {
        routed = rangeBits(searcher, field, DocRouter.DEFAULT.fromString(spec.range().get()));
        rangeCache.putIfAbsent(key, routed);
      }
      selected.and(routed);
    }
    return new Scope(hasBlocks(searcher) ? expandToBlocks(searcher, selected) : selected);
  }

  static boolean hasBlocks(SolrIndexSearcher searcher) throws IOException {
    IndexSchema schema = searcher.getSchema();
    if (!schema.isUsableForChildDocs()) {
      return false;
    }
    return (schema.getFieldOrNull(IndexSchema.NEST_PATH_FIELD_NAME) != null
            && anyLiveDocument(searcher, IndexSchema.NEST_PATH_FIELD_NAME))
        || anyBlockOfSeveralLiveDocuments(searcher);
  }

  static SchemaField routeField(IndexSchema schema, Optional<String> configured) {
    SchemaField field =
        configured
            .map(schema::getField)
            .orElseGet(
                () ->
                    schema.isUsableForChildDocs()
                        ? schema.getField(IndexSchema.ROOT_FIELD_NAME)
                        : schema.getUniqueKeyField());
    if (!field.indexed() || !(field.getType() instanceof StrField) || field.multiValued()) {
      throw new SolrException(
          ErrorCode.BAD_REQUEST,
          "Route field " + field.getName() + " must be an indexed, single valued string field");
    }
    return field;
  }

  long count() {
    return count;
  }

  int maxDoc() {
    return docs.length();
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
    int base = leaf.docBase;
    int end = base + leaf.reader().maxDoc();
    FixedBitSet slice = new FixedBitSet(leaf.reader().maxDoc());
    for (int doc = nextDoc(base); doc < end; doc = nextDoc(doc + 1)) {
      slice.set(doc - base);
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

  static int hash(CharSequence routeValue) {
    for (int i = 0; i < routeValue.length(); i++) {
      if (routeValue.charAt(i) == CompositeIdRouter.SEPARATOR) {
        return ROUTER.sliceHash(routeValue.toString(), null, null, null);
      }
    }
    return Hash.murmurhash3_x86_32(routeValue, 0, routeValue.length(), 0);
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
    if (set instanceof BitDocSet bits && bits.getBits().length() == maxDoc) {
      return bits.getBits().clone();
    }
    FixedBitSet bits = new FixedBitSet(maxDoc);
    DocIterator iterator = set.iterator();
    while (iterator.hasNext()) {
      bits.set(iterator.nextDoc());
    }
    return bits;
  }

  private static FixedBitSet rangeBits(
      SolrIndexSearcher searcher, SchemaField field, DocRouter.Range range) throws IOException {
    FixedBitSet kept = new FixedBitSet(searcher.maxDoc());
    forEachTerm(
        searcher,
        field,
        (leaf, value, postings) -> {
          if (range.includes(hash(value))) {
            Bits live = leaf.reader().getLiveDocs();
            for (int doc = postings.nextDoc();
                doc != DocIdSetIterator.NO_MORE_DOCS;
                doc = postings.nextDoc()) {
              if (live == null || live.get(doc)) {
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
    int[][] members = {new int[16]};
    forEachTerm(
        searcher,
        searcher.getSchema().getField(IndexSchema.ROOT_FIELD_NAME),
        (leaf, value, postings) -> {
          Bits live = leaf.reader().getLiveDocs();
          int size = 0;
          boolean any = false;
          for (int doc = postings.nextDoc();
              doc != DocIdSetIterator.NO_MORE_DOCS;
              doc = postings.nextDoc()) {
            if (live == null || live.get(doc)) {
              if (size == members[0].length) {
                members[0] = Arrays.copyOf(members[0], size * 2);
              }
              members[0][size++] = leaf.docBase + doc;
              any |= selected.get(leaf.docBase + doc);
            }
          }
          if (any) {
            for (int i = 0; i < size; i++) {
              expanded.set(members[0][i]);
            }
          }
        });
    return expanded;
  }

  private static boolean anyLiveDocument(SolrIndexSearcher searcher, String field)
      throws IOException {
    for (LeafReaderContext leaf : searcher.getRawReader().leaves()) {
      Terms terms = leaf.reader().terms(field);
      if (terms == null) {
        continue;
      }
      Bits live = leaf.reader().getLiveDocs();
      TermsEnum termsEnum = terms.iterator();
      PostingsEnum postings = null;
      for (BytesRef term = termsEnum.next(); term != null; term = termsEnum.next()) {
        postings = termsEnum.postings(postings, PostingsEnum.NONE);
        for (int doc = postings.nextDoc();
            doc != DocIdSetIterator.NO_MORE_DOCS;
            doc = postings.nextDoc()) {
          if (live == null || live.get(doc)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean anyBlockOfSeveralLiveDocuments(SolrIndexSearcher searcher)
      throws IOException {
    for (LeafReaderContext leaf : searcher.getRawReader().leaves()) {
      Terms terms = leaf.reader().terms(IndexSchema.ROOT_FIELD_NAME);
      if (terms == null || terms.getDocCount() <= terms.size()) {
        continue;
      }
      Bits live = leaf.reader().getLiveDocs();
      TermsEnum termsEnum = terms.iterator();
      PostingsEnum postings = null;
      for (BytesRef term = termsEnum.next(); term != null; term = termsEnum.next()) {
        if (termsEnum.docFreq() < 2) {
          continue;
        }
        postings = termsEnum.postings(postings, PostingsEnum.NONE);
        int liveMembers = 0;
        for (int doc = postings.nextDoc();
            doc != DocIdSetIterator.NO_MORE_DOCS && liveMembers < 2;
            doc = postings.nextDoc()) {
          if (live == null || live.get(doc)) {
            liveMembers++;
          }
        }
        if (liveMembers > 1) {
          return true;
        }
      }
    }
    return false;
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
        CharsRef value = field.getType().indexedToReadable(term, chars);
        postings = termsEnum.postings(postings, PostingsEnum.NONE);
        visitor.visit(leaf, value, postings);
      }
    }
  }

  @FunctionalInterface
  private interface TermVisitor {
    void visit(LeafReaderContext leaf, CharSequence value, PostingsEnum postings)
        throws IOException;
  }

  record DocRange(int from, int to) {}
}
