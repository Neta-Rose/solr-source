package com.example.solr.clausestats;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.FixedWeightQuery;
import java.io.IOException;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause.Occur;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.Weight;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TapQueryTest {

  private static ByteBuffersDirectory directory;
  private static DirectoryReader reader;
  private static IndexSearcher searcher;

  @BeforeAll
  static void index() throws IOException {
    directory = new ByteBuffersDirectory();
    try (IndexWriter writer =
        new IndexWriter(directory, new IndexWriterConfig(new StandardAnalyzer()))) {
      for (int i = 0; i < 20; i++) {
        Document doc = new Document();
        doc.add(
            new Field("content", i % 2 == 0 ? "alpha beta" : "gamma", TextField.TYPE_NOT_STORED));
        writer.addDocument(doc);
      }
    }
    reader = DirectoryReader.open(directory);
    searcher = new IndexSearcher(reader);
  }

  @AfterAll
  static void close() throws IOException {
    reader.close();
    directory.close();
  }

  private static TermQuery term(String text) {
    return new TermQuery(new Term("content", text));
  }

  private static TapQuery tap(String tag, String text, Optional<CollectMode> collect) {
    return new TapQuery(term(text), tag, collect);
  }

  @Test
  void identityCoversTagCollectModeAndInnerQuery() {
    TapQuery query = tap("x", "alpha", Optional.empty());

    assertThat(query)
        .isEqualTo(tap("x", "alpha", Optional.empty()))
        .hasSameHashCodeAs(tap("x", "alpha", Optional.empty()));
    assertThat(query)
        .isNotEqualTo(tap("y", "alpha", Optional.empty()))
        .isNotEqualTo(tap("x", "alpha", Optional.of(CollectMode.COUNT)))
        .isNotEqualTo(tap("x", "gamma", Optional.empty()))
        .isNotEqualTo(term("alpha"));
  }

  @Test
  void rewriteKeepsTheSameInstanceWhenTheInnerQueryIsStable() throws IOException {
    TapQuery query = tap("x", "alpha", Optional.empty());

    assertThat(query.rewrite(searcher)).isSameAs(query);
  }

  @Test
  void rewriteRewrapsARewrittenInnerQuery() throws IOException {
    Query single = new BooleanQuery.Builder().add(term("alpha"), Occur.SHOULD).build();
    TapQuery query = new TapQuery(single, "mytag", Optional.of(CollectMode.COUNT));

    Query rewritten = query.rewrite(searcher);

    assertThat(rewritten)
        .isNotSameAs(query)
        .isEqualTo(new TapQuery(term("alpha"), "mytag", Optional.of(CollectMode.COUNT)));
    assertThat(rewritten.rewrite(searcher)).isSameAs(rewritten);
  }

  @Test
  void visitingIsTransparent() {
    Query inner =
        new BooleanQuery.Builder()
            .add(term("alpha"), Occur.SHOULD)
            .add(term("beta"), Occur.SHOULD)
            .build();
    Set<Term> plain = new HashSet<>();
    Set<Term> tapped = new HashSet<>();

    inner.visit(QueryVisitor.termCollector(plain));
    new TapQuery(inner, "x", Optional.empty()).visit(QueryVisitor.termCollector(tapped));

    assertThat(tapped).isNotEmpty().isEqualTo(plain);
  }

  @Test
  void toStringNamesTheTagAndTheInnerQuery() {
    assertThat(tap("content.phrase", "alpha", Optional.empty()).toString("content"))
        .isEqualTo("tap(content.phrase,alpha)");
  }

  @Test
  void withoutARequestTheInnerWeightIsReturnedItself() throws IOException {
    FixedWeightQuery inner = new FixedWeightQuery(term("alpha"));

    Weight weight =
        new TapQuery(inner, "x", Optional.empty()).createWeight(searcher, ScoreMode.COMPLETE, 1f);

    assertThat(weight).isSameAs(inner.weight(searcher));
  }
}
