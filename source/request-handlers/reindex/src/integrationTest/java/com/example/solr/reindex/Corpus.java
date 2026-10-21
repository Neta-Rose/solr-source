package com.example.solr.reindex;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrInputDocument;

final class Corpus {

  static final int CATEGORIES = 5;

  private Corpus() {}

  static List<SolrInputDocument> documents(int from, int to) {
    return IntStream.range(from, to).mapToObj(Corpus::document).toList();
  }

  static SolrInputDocument document(int n) {
    SolrInputDocument doc = new SolrInputDocument();
    doc.addField("id", id(n));
    doc.addField("title", "Title " + n + " of the corpus");
    doc.addField("body", "Body text number " + n + " with words alpha beta gamma");
    doc.addField("category", category(n));
    doc.addField("num", (long) n);
    doc.addField("ts", Date.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(n)));
    doc.addField("tags", "tag-" + (n % 7));
    doc.addField("tags", "tag-" + (n % 11));
    return doc;
  }

  static SolrInputDocument stale(int n) {
    SolrInputDocument doc = document(n);
    doc.setField("title", "stale");
    return doc;
  }

  static SolrInputDocument orphan(int n) {
    SolrInputDocument doc = new SolrInputDocument();
    doc.addField("id", "orphan-" + n);
    doc.addField("title", "only on the target");
    doc.addField("category", "orphan");
    return doc;
  }

  static String id(int n) {
    return "doc-%05d".formatted(n);
  }

  static String category(int n) {
    return "cat-" + (n % CATEGORIES);
  }
}
