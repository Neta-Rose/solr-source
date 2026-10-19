package com.example.solr.namedhighlighting;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Matches;
import org.apache.lucene.search.MatchesUtils;
import org.apache.lucene.search.NamedMatches;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MatchesRecordingQueryTest {

  private static ByteBuffersDirectory directory;
  private static DirectoryReader reader;
  private static IndexSearcher searcher;
  private static LeafReaderContext leaf;

  @BeforeAll
  static void index() throws IOException {
    directory = new ByteBuffersDirectory();
    try (IndexWriter writer =
        new IndexWriter(directory, new IndexWriterConfig(new StandardAnalyzer()))) {
      Document doc = new Document();
      doc.add(new Field("body", "alpha beta", TextField.TYPE_NOT_STORED));
      writer.addDocument(doc);
    }
    reader = DirectoryReader.open(directory);
    searcher = new IndexSearcher(reader);
    leaf = reader.leaves().getFirst();
  }

  @AfterAll
  static void close() throws IOException {
    reader.close();
    directory.close();
  }

  private static Set<Term> terms(Query query) {
    Set<Term> terms = new HashSet<>();
    query.visit(QueryVisitor.termCollector(terms));
    return terms;
  }

  @Test
  void recordsTheRootMatchesWithTheirNames() throws IOException {
    LastMatches last = new LastMatches();
    Query query =
        new MatchesRecordingQuery(
            NamedMatches.wrapQuery("a", new TermQuery(new Term("body", "alpha"))), last);

    Matches returned =
        searcher
            .rewrite(query)
            .createWeight(searcher, ScoreMode.COMPLETE_NO_SCORES, 1f)
            .matches(leaf, 0);

    assertThat(last.take()).isSameAs(returned);
    assertThat(last.take()).isNull();
    assertThat(NamedMatches.findNamedMatches(returned))
        .extracting(NamedMatches::getName)
        .containsExactly("a");
  }

  @Test
  void aMissRecordsNull() throws IOException {
    LastMatches last = new LastMatches();
    last.record(MatchesUtils.MATCH_WITH_NO_TERMS);
    Query query = new MatchesRecordingQuery(new TermQuery(new Term("body", "gamma")), last);

    query.createWeight(searcher, ScoreMode.COMPLETE_NO_SCORES, 1f).matches(leaf, 0);

    assertThat(last.take()).isNull();
  }

  @Test
  void rewritingKeepsTheRecorder() throws IOException {
    LastMatches last = new LastMatches();
    Query query = new MatchesRecordingQuery(new PrefixQuery(new Term("body", "al")), last);

    Query rewritten = searcher.rewrite(query);
    rewritten.createWeight(searcher, ScoreMode.COMPLETE_NO_SCORES, 1f).matches(leaf, 0);

    assertThat(rewritten).isInstanceOf(MatchesRecordingQuery.class);
    assertThat(last.take()).isNotNull();
  }

  @Test
  void isTransparentToTermExtraction() {
    Query inner = NamedMatches.wrapQuery("a", new TermQuery(new Term("body", "alpha")));

    assertThat(terms(new MatchesRecordingQuery(inner, new LastMatches())))
        .isEqualTo(terms(inner))
        .containsExactly(new Term("body", "alpha"));
  }

  @Test
  void equalityIsPerRecorder() {
    Query inner = new TermQuery(new Term("body", "alpha"));
    LastMatches last = new LastMatches();

    assertThat(new MatchesRecordingQuery(inner, last))
        .isEqualTo(new MatchesRecordingQuery(inner, last))
        .hasSameHashCodeAs(new MatchesRecordingQuery(inner, last))
        .isNotEqualTo(new MatchesRecordingQuery(inner, new LastMatches()));
  }
}
