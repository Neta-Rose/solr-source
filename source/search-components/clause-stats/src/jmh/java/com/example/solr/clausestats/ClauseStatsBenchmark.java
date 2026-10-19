package com.example.solr.clausestats;

import java.io.IOException;
import java.util.Optional;
import java.util.stream.IntStream;
import org.apache.lucene.analysis.core.WhitespaceAnalyzer;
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
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopScoreDocCollectorManager;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrQueryRequestBase;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.SolrQueryResponse;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/** Exhaustive scoring of a 10-clause disjunction over 200k documents, with and without taps. */
@State(Scope.Benchmark)
public class ClauseStatsBenchmark {

  private static final int DOCS = 200_000;
  private static final int CLAUSES = 10;

  @Param({"untapped", "disabled", "count", "score"})
  public String mode;

  private ByteBuffersDirectory directory;
  private DirectoryReader reader;
  private IndexSearcher searcher;
  private Query query;
  private ClauseStatsParams params;

  @Setup
  public void setUp() throws IOException {
    directory = new ByteBuffersDirectory();
    try (IndexWriter writer =
        new IndexWriter(directory, new IndexWriterConfig(new WhitespaceAnalyzer()))) {
      for (int doc = 0; doc < DOCS; doc++) {
        int id = doc;
        String text =
            IntStream.range(0, CLAUSES)
                .filter(t -> id % (t + 2) == 0)
                .mapToObj(t -> "t" + t)
                .reduce("always", (a, b) -> a + " " + b);
        Document document = new Document();
        document.add(new Field("content", text, TextField.TYPE_NOT_STORED));
        writer.addDocument(document);
      }
      writer.forceMerge(4);
    }
    reader = DirectoryReader.open(directory);
    searcher = new IndexSearcher(reader);
    searcher.setQueryCache(null);
    BooleanQuery.Builder bool = new BooleanQuery.Builder();
    IntStream.range(0, CLAUSES)
        .forEach(
            t -> {
              Query term = new TermQuery(new Term("content", "t" + t));
              bool.add(
                  mode.equals("untapped") ? term : new TapQuery(term, "t" + t, Optional.empty()),
                  Occur.SHOULD);
            });
    query = bool.build();
    ModifiableSolrParams request = new ModifiableSolrParams();
    request.set(ClauseStatsParams.COLLECT, mode.equals("count") ? "count" : "score");
    params = ClauseStatsParams.parse(request);
  }

  @TearDown
  public void tearDown() throws IOException {
    reader.close();
    directory.close();
  }

  @Benchmark
  public long search() throws IOException {
    if (mode.equals("untapped") || mode.equals("disabled")) {
      return run();
    }
    SolrQueryRequest request = new SolrQueryRequestBase(null, new ModifiableSolrParams()) {};
    new ClauseStatsContext(params, Optional.empty(), true).installOn(request);
    SolrRequestInfo.setRequestInfo(new SolrRequestInfo(request, new SolrQueryResponse()));
    try {
      return run();
    } finally {
      SolrRequestInfo.clearRequestInfo();
    }
  }

  private long run() throws IOException {
    return searcher
        .search(query, new TopScoreDocCollectorManager(10, Integer.MAX_VALUE))
        .totalHits
        .value();
  }
}
