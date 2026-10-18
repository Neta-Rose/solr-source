package com.example.solr.clausestats;

import static com.example.solr.testing.Documents.doc;

import java.util.List;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrInputDocument;

/**
 * Documents whose per-term counts are known analytically: {@code alpha} in every 2nd, {@code beta}
 * every 3rd, {@code gamma} every 5th, {@code delta} (three times) every 7th, {@code always} in all.
 */
final class Corpus {

  private Corpus() {}

  static List<SolrInputDocument> of(int size) {
    return IntStream.range(0, size).mapToObj(Corpus::document).toList();
  }

  static long matching(int size, int every) {
    return ((long) size + every - 1) / every;
  }

  private static SolrInputDocument document(int i) {
    StringBuilder content = new StringBuilder("always");
    if (i % 2 == 0) {
      content.append(" alpha");
    }
    if (i % 3 == 0) {
      content.append(" beta");
    }
    if (i % 5 == 0) {
      content.append(" gamma");
    }
    if (i % 7 == 0) {
      content.append(" delta delta delta");
    }
    return doc(
        "id",
        String.valueOf(i),
        "content",
        content.toString(),
        "title",
        "doc " + i,
        "category",
        "cat" + i % 5,
        "num",
        i);
  }
}
