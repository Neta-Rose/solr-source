package com.example.solr.clausestats;

import static com.example.solr.testing.Documents.doc;
import static com.example.solr.testing.Params.params;

import com.example.solr.testing.EmbeddedSolr;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/** End-to-end request latency over 200k documents, by sort and with clause stats off or on. */
@State(Scope.Benchmark)
public class SolrRequestBenchmark {

  private static final int DOCS = 200_000;
  private static final int CLAUSES = 10;

  @Param({"score desc", "num desc"})
  public String sort;

  @Param({"false", "true"})
  public String clauseStats;

  private EmbeddedSolr solr;
  private ModifiableSolrParams request;

  @Setup
  public void setUp() throws Exception {
    solr = EmbeddedSolr.start(configSet());
    for (int batch = 0; batch < DOCS; batch += 20_000) {
      solr.index(documents(batch, batch + 20_000));
    }
    request = params("rows", "10", "sort", sort, "clauseStats", clauseStats);
    StringBuilder q = new StringBuilder("{!bool cache=false");
    for (int t = 0; t < CLAUSES; t++) {
      q.append(" should=$c").append(t);
      request.set("c" + t, "{!tap tag=t" + t + " v=$q" + t + "}");
      request.set("q" + t, "content:t" + t);
    }
    request.set("q", q.append('}').toString());
  }

  @TearDown
  public void tearDown() throws Exception {
    solr.close();
  }

  @Benchmark
  public Object search() {
    return solr.query(request);
  }

  private static List<SolrInputDocument> documents(int from, int to) {
    return IntStream.range(from, to)
        .mapToObj(
            i ->
                doc(
                    "id", String.valueOf(i),
                    "num", i,
                    "content",
                        IntStream.range(0, CLAUSES)
                            .filter(t -> i % (t + 2) == 0)
                            .mapToObj(t -> "t" + t)
                            .reduce("always", (a, b) -> a + " " + b)))
        .toList();
  }

  private static Path configSet() throws IOException {
    Path dir = Files.createTempDirectory("clausestats-conf");
    for (String file : List.of("schema.xml", "solrconfig.xml")) {
      try (InputStream in =
          SolrRequestBenchmark.class.getResourceAsStream("/clausestats/" + file)) {
        Files.copy(in, dir.resolve(file));
      }
    }
    return dir;
  }
}
