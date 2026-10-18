package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Optional;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LeafCollector;
import org.apache.lucene.search.Scorable;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Scorer;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.Weight;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The tap must observe every scored document whichever path Lucene uses to reach the scorer. */
class TapWeightTest {

  private static final int DOCS = 100;
  private static final int ALPHA = DOCS / 2;

  private static ByteBuffersDirectory directory;
  private static DirectoryReader reader;
  private static IndexSearcher searcher;
  private static LeafReaderContext leaf;

  @BeforeAll
  static void index() throws IOException {
    directory = new ByteBuffersDirectory();
    try (IndexWriter writer =
        new IndexWriter(directory, new IndexWriterConfig(new StandardAnalyzer()))) {
      for (int i = 0; i < DOCS; i++) {
        Document doc = new Document();
        doc.add(new Field("content", i % 2 == 0 ? "alpha" : "beta", TextField.TYPE_NOT_STORED));
        writer.addDocument(doc);
      }
      writer.forceMerge(1);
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

  private static TapWeight tap(ClauseAccumulator accumulator, CollectMode collect)
      throws IOException {
    TermQuery alpha = new TermQuery(new Term("content", "alpha"));
    Weight inner = searcher.createWeight(alpha, ScoreMode.COMPLETE, 1f);
    return new TapWeight(
        new TapQuery(alpha, "t", Optional.empty()),
        inner,
        accumulator,
        collect,
        ClauseStatsParams.parse(params()));
  }

  @Test
  void neverOffersAShortcutThatWouldSkipScoring() throws IOException {
    TapWeight weight = tap(new ClauseAccumulator(CollectMode.SCORE), CollectMode.SCORE);

    assertThat(weight.getQuery()).isInstanceOf(TapQuery.class);
    assertThat(weight.count(leaf)).isEqualTo(-1);
    assertThat(weight.isCacheable(leaf)).isFalse();
  }

  @ParameterizedTest
  @EnumSource(CollectMode.class)
  void countsEveryDocumentScoredThroughTheScorer(CollectMode collect) throws IOException {
    ClauseAccumulator accumulator = new ClauseAccumulator(collect);
    Scorer scorer = tap(accumulator, collect).scorer(leaf);

    while (scorer.iterator().nextDoc() != DocIdSetIterator.NO_MORE_DOCS) {
      scorer.score();
      scorer.score();
    }

    assertThat(accumulator.totals().docCount()).isEqualTo(ALPHA);
    assertThat(accumulator.totals().collected()).isEqualTo(collect);
  }

  @Test
  void countsEveryDocumentScoredThroughTheBulkScorer() throws IOException {
    ClauseAccumulator accumulator = new ClauseAccumulator(CollectMode.SCORE);

    tap(accumulator, CollectMode.SCORE)
        .bulkScorer(leaf)
        .score(new ScoringCollector(), null, 0, DocIdSetIterator.NO_MORE_DOCS);

    assertThat(accumulator.totals().docCount()).isEqualTo(ALPHA);
    assertThat(accumulator.totals().scoreSum()).isPositive();
  }

  @Test
  void documentsThatAreNeverScoredAreNotCounted() throws IOException {
    ClauseAccumulator accumulator = new ClauseAccumulator(CollectMode.SCORE);
    Scorer scorer = tap(accumulator, CollectMode.SCORE).scorer(leaf);

    while (scorer.iterator().nextDoc() != DocIdSetIterator.NO_MORE_DOCS) {
      // iterate only
    }

    assertThat(accumulator.totals().docCount()).isZero();
  }

  private static final class ScoringCollector implements LeafCollector {
    private Scorable scorer;

    @Override
    public void setScorer(Scorable scorer) {
      this.scorer = scorer;
    }

    @Override
    public void collect(int doc) throws IOException {
      scorer.score();
    }
  }
}
