package com.example.solr.reindex;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.queries.function.FunctionQuery;
import org.apache.lucene.queries.function.FunctionValues;
import org.apache.lucene.queries.function.ValueSource;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.util.Hash;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.FunctionQParserPlugin;
import org.apache.solr.search.QParser;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.search.SyntaxError;

@RequiredArgsConstructor
final class Digester {

  private final SolrIndexSearcher searcher;
  private final Predicate<String> compared;
  private final List<ValueSource> newer;
  private final Set<String> hashed = new TreeSet<>();

  record Digest(long hash, List<Double> newer, long version) {

    Digest {
      newer = List.copyOf(newer);
    }

    int compareNewer(Digest other) {
      return IntStream.range(0, newer.size())
          .map(i -> Double.compare(newer.get(i), other.newer.get(i)))
          .filter(order -> order != 0)
          .findFirst()
          .orElse(0);
    }
  }

  static Digester of(
      SolrIndexSearcher searcher,
      Predicate<String> compared,
      List<String> newer,
      SolrQueryRequest request) {
    return new Digester(
        searcher,
        compared,
        newer.stream().map(expression -> valueSource(expression, request)).toList());
  }

  Set<String> hashedFields() {
    return Set.copyOf(hashed);
  }

  List<Digest> digest(List<Integer> docs) throws IOException {
    int[] ascending = docs.stream().mapToInt(Integer::intValue).sorted().toArray();
    List<StoredDocuments.Versioned> stored = new StoredDocuments(searcher).read(ascending);
    double[][] keys = newerKeys(ascending);
    return docs.stream()
        .map(
            doc -> {
              int at = Arrays.binarySearch(ascending, doc);
              StoredDocuments.Versioned entry = stored.get(at);
              return new Digest(
                  hash(entry.document()),
                  Arrays.stream(keys[at]).boxed().toList(),
                  entry.version());
            })
        .toList();
  }

  private long hash(SolrInputDocument document) {
    String key = searcher.getSchema().getUniqueKeyField().getName();
    StringBuilder canonical = new StringBuilder();
    document.getFieldNames().stream()
        .filter(name -> !name.equals(key) && compared.test(name))
        .sorted()
        .forEach(
            name -> {
              hashed.add(name);
              canonical.append(name).append('\u0000');
              document
                  .getFieldValues(name)
                  .forEach(value -> canonical.append(canonical(value)).append('\u0001'));
            });
    byte[] bytes = canonical.toString().getBytes(StandardCharsets.UTF_8);
    Hash.LongPair hash = new Hash.LongPair();
    Hash.murmurhash3_x64_128(bytes, 0, bytes.length, 0, hash);
    return hash.val1;
  }

  private static String canonical(Object value) {
    if (value instanceof Date date) {
      return Long.toString(date.toInstant().toEpochMilli());
    }
    if (value instanceof Float || value instanceof Double) {
      return Double.toString(((Number) value).doubleValue());
    }
    if (value instanceof Number number) {
      return Long.toString(number.longValue());
    }
    if (value instanceof byte[] bytes) {
      return Base64.getEncoder().encodeToString(bytes);
    }
    return String.valueOf(value);
  }

  private double[][] newerKeys(int[] ascending) throws IOException {
    double[][] keys = new double[ascending.length][newer.size()];
    if (newer.isEmpty()) {
      return keys;
    }
    List<LeafReaderContext> leaves = searcher.getTopReaderContext().leaves();
    Map<Object, Object> context = ValueSource.newContext(searcher);
    for (ValueSource source : newer) {
      source.createWeight(context, searcher);
    }
    IdentityHashMap<LeafReaderContext, FunctionValues[]> values = new IdentityHashMap<>();
    for (int i = 0; i < ascending.length; i++) {
      LeafReaderContext leaf = leaves.get(ReaderUtil.subIndex(ascending[i], leaves));
      FunctionValues[] perLeaf = values.computeIfAbsent(leaf, l -> functionValues(context, l));
      int local = ascending[i] - leaf.docBase;
      for (int k = 0; k < perLeaf.length; k++) {
        keys[i][k] =
            perLeaf[k].exists(local) ? perLeaf[k].doubleVal(local) : Double.NEGATIVE_INFINITY;
      }
    }
    return keys;
  }

  private FunctionValues[] functionValues(Map<Object, Object> context, LeafReaderContext leaf) {
    try {
      FunctionValues[] perLeaf = new FunctionValues[newer.size()];
      for (int k = 0; k < perLeaf.length; k++) {
        perLeaf[k] = newer.get(k).getValues(context, leaf);
      }
      return perLeaf;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static ValueSource valueSource(String expression, SolrQueryRequest request) {
    try {
      if (QParser.getParser(expression, FunctionQParserPlugin.NAME, request).getQuery()
          instanceof FunctionQuery function) {
        return function.getValueSource();
      }
    } catch (SyntaxError e) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Invalid compare.newer: " + expression, e);
    }
    throw new SolrException(
        ErrorCode.BAD_REQUEST, "compare.newer must be a function query: " + expression);
  }
}
