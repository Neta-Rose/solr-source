package com.example.solr.namedhighlighting;

import static org.apache.lucene.search.BooleanClause.Occur.MUST;
import static org.apache.lucene.search.BooleanClause.Occur.MUST_NOT;
import static org.apache.lucene.search.BooleanClause.Occur.SHOULD;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.text.BreakIterator;
import java.util.Comparator;
import java.util.Map;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.FieldType;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexOptions;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.NamedMatches;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.WildcardQuery;
import org.apache.lucene.search.uhighlight.DefaultPassageFormatter;
import org.apache.lucene.search.uhighlight.FieldHighlighter;
import org.apache.lucene.search.uhighlight.FieldOffsetStrategy;
import org.apache.lucene.search.uhighlight.Passage;
import org.apache.lucene.search.uhighlight.PassageFormatter;
import org.apache.lucene.search.uhighlight.PassageScorer;
import org.apache.lucene.search.uhighlight.UnifiedHighlighter;
import org.apache.lucene.search.uhighlight.WholeBreakIterator;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NamedFieldHighlighterTest {

  private static final String POSTINGS = "postings";
  private static final String ANALYSIS = "analysis";
  private static final String TEXT = "nike air max red shoes";

  private static final Analyzer ANALYZER = new StandardAnalyzer();
  private static ByteBuffersDirectory directory;
  private static DirectoryReader reader;
  private static IndexSearcher searcher;

  @BeforeAll
  static void index() throws IOException {
    FieldType withOffsets = new FieldType(TextField.TYPE_STORED);
    withOffsets.setIndexOptions(IndexOptions.DOCS_AND_FREQS_AND_POSITIONS_AND_OFFSETS);
    directory = new ByteBuffersDirectory();
    try (IndexWriter writer = new IndexWriter(directory, new IndexWriterConfig(ANALYZER))) {
      Document doc = new Document();
      doc.add(new Field(POSTINGS, TEXT, withOffsets));
      doc.add(new Field(ANALYSIS, TEXT, TextField.TYPE_STORED));
      writer.addDocument(doc);
    }
    reader = DirectoryReader.open(directory);
    searcher = new IndexSearcher(reader);
  }

  @AfterAll
  static void close() throws IOException {
    reader.close();
    directory.close();
  }

  private static Query term(String field, String text) {
    return new TermQuery(new Term(field, text));
  }

  private static Query named(String name, Query query) {
    return NamedMatches.wrapQuery(name, query);
  }

  private static Query should(Query... clauses) {
    BooleanQuery.Builder builder = new BooleanQuery.Builder();
    for (Query clause : clauses) {
      builder.add(clause, SHOULD);
    }
    return builder.build();
  }

  private static Object highlight(String field, Query query) throws IOException {
    return new TestHighlighter().highlight(field, query);
  }

  private static FieldHighlights highlightsByName(String field, Query query) throws IOException {
    Object highlights = highlight(field, query);
    assertThat(highlights).isInstanceOf(FieldHighlights.class);
    return (FieldHighlights) highlights;
  }

  @ParameterizedTest
  @ValueSource(strings = {POSTINGS, ANALYSIS})
  void eachNameHighlightsOnlyItsOwnClause(String field) throws IOException {
    FieldHighlights highlights =
        highlightsByName(
            field, should(named("brand", term(field, "nike")), named("color", term(field, "red"))));

    assertThat(highlights.highlights()).isEqualTo("[nike] air max [red] shoes");
    assertThat(highlights.byName())
        .containsExactly(
            Map.entry("brand", "[nike] air max red shoes"),
            Map.entry("color", "nike air max [red] shoes"));
  }

  @Test
  void aNamedPhraseHighlightsAsOneSpan() throws IOException {
    Query phrase = new PhraseQuery(POSTINGS, "air", "max");

    assertThat(
            highlightsByName(POSTINGS, should(named("model", phrase), term(POSTINGS, "red")))
                .byName())
        .containsExactly(Map.entry("model", "nike [air max] red shoes"));
  }

  @Test
  void aNamedMultiTermQueryHighlightsWhatItMatched() throws IOException {
    Query wildcard = new WildcardQuery(new Term(POSTINGS, "sh*"));

    assertThat(highlightsByName(POSTINGS, should(named("prefix", wildcard))).byName())
        .containsExactly(Map.entry("prefix", "nike air max red [shoes]"));
  }

  @Test
  void clausesSharingANameHighlightTogether() throws IOException {
    Query query =
        should(named("words", term(POSTINGS, "nike")), named("words", term(POSTINGS, "shoes")));

    assertThat(highlightsByName(POSTINGS, query).byName())
        .containsExactly(Map.entry("words", "[nike] air max red [shoes]"));
  }

  @Test
  void aNestedNameHighlightsInsideItsParent() throws IOException {
    Query query =
        should(
            named("outer", should(named("inner", term(POSTINGS, "air")), term(POSTINGS, "shoes"))));

    assertThat(highlightsByName(POSTINGS, query).byName())
        .containsExactly(
            Map.entry("inner", "nike [air] max red shoes"),
            Map.entry("outer", "nike [air] max red [shoes]"));
  }

  @Test
  void aNameWithoutMatchesInTheDocumentIsAbsent() throws IOException {
    Query query =
        should(named("brand", term(POSTINGS, "nike")), named("missing", term(POSTINGS, "adidas")));

    assertThat(highlightsByName(POSTINGS, query).byName()).containsOnlyKeys("brand");
  }

  @Test
  void anExcludedNameIsNeverHighlighted() throws IOException {
    Query query =
        new BooleanQuery.Builder()
            .add(named("brand", term(POSTINGS, "nike")), MUST)
            .add(named("excluded", term(POSTINGS, "adidas")), MUST_NOT)
            .build();

    assertThat(highlightsByName(POSTINGS, query).byName()).containsOnlyKeys("brand");
  }

  @Test
  void withoutNamesTheResultIsTheStockHighlight() throws IOException {
    Query query = should(term(POSTINGS, "nike"), term(POSTINGS, "red"));

    assertThat(highlight(POSTINGS, query)).isEqualTo("[nike] air max [red] shoes");
  }

  @Test
  void aDocumentTheQueryMissesHasNoHighlights() throws IOException {
    assertThat(highlight(POSTINGS, named("brand", term(POSTINGS, "adidas")))).isNull();
  }

  @Test
  void aNameOnAnotherFieldIsNotHighlightedWhenFieldsMustMatch() throws IOException {
    Query query = should(named("brand", term(ANALYSIS, "nike")), term(POSTINGS, "red"));

    assertThat(highlight(POSTINGS, query)).isEqualTo("nike air max [red] shoes");
  }

  private static final class TestHighlighter extends UnifiedHighlighter {

    private final LastMatches lastMatches = new LastMatches();

    TestHighlighter() {
      super(
          UnifiedHighlighter.builder(NamedFieldHighlighterTest.searcher, ANALYZER)
              .withWeightMatches(true)
              .withMaxNoHighlightPassages(0)
              .withBreakIterator(WholeBreakIterator::new)
              .withFormatter(new DefaultPassageFormatter("[", "]", "...", false)));
    }

    Object highlight(String field, Query query) throws IOException {
      return highlightFieldsAsObjects(
              new String[] {field},
              new MatchesRecordingQuery(query, lastMatches),
              new int[] {0},
              new int[] {1})
          .get(field)[0];
    }

    @Override
    protected FieldHighlighter newFieldHighlighter(
        String field,
        FieldOffsetStrategy fieldOffsetStrategy,
        BreakIterator breakIterator,
        PassageScorer passageScorer,
        int maxPassages,
        int maxNoHighlightPassages,
        PassageFormatter passageFormatter,
        Comparator<Passage> passageSortComparator) {
      return new NamedFieldHighlighter(
          field,
          fieldOffsetStrategy,
          breakIterator,
          passageScorer,
          maxPassages,
          maxNoHighlightPassages,
          passageFormatter,
          passageSortComparator,
          getFieldMatcher(field),
          lastMatches);
    }
  }
}
