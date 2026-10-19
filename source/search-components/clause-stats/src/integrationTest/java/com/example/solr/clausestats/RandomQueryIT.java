package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolrExtension;
import com.example.solr.testing.Responses;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.noggit.JSONUtil;

/**
 * Differential test over random nested boolean queries. A clause in a scoring position must report
 * exactly the documents of the result set that it and every enclosing bool match; a clause outside
 * one must report nothing. Each case is reproducible from its seed.
 */
class RandomQueryIT {

  private static final List<String> LEAVES =
      List.of(
          "content:alpha",
          "content:beta",
          "content:gamma",
          "content:delta",
          "content:always",
          "content:nomatch",
          "content:\"alpha beta\"",
          "num:[0 TO 499]",
          "num:[300 TO 1499]",
          "category:cat1",
          "category:cat3");
  private static final List<String> OCCURS =
      List.of("should", "should", "must", "filter", "must_not");
  private static final List<String[]> REQUEST_OPTIONS =
      List.of(
          new String[] {"rows", "10"},
          new String[] {"rows", "0"},
          new String[] {"rows", "10", "sort", "score desc, id asc"},
          new String[] {"rows", "10", "sort", "num desc", "fl", "id,score"},
          new String[] {"rows", "10", "sort", "id asc, score desc"},
          new String[] {"rows", "5", "start", "50"},
          new String[] {"rows", "10", "multiThreaded", "true"},
          new String[] {"rows", "10", "fq", "category:(cat0 OR cat2 OR cat4)"});

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("clausestats");

  @BeforeAll
  static void index() {
    List<SolrInputDocument> corpus = Corpus.of(3_000);
    IntStream.range(0, 4).forEach(i -> SOLR.index(corpus.subList(i * 750, (i + 1) * 750)));
  }

  static LongStream seeds() {
    return LongStream.rangeClosed(1, 200);
  }

  @ParameterizedTest(name = "seed {0}")
  @MethodSource("seeds")
  void scoringClausesMatchTheOracleAndOthersReportNothing(long seed) {
    Random random = new Random(seed);
    Bool root = Bool.random(random, 0, new int[1]);
    String[] options = REQUEST_OPTIONS.get(random.nextInt(REQUEST_OPTIONS.size()));
    String query = root.json();

    ClauseStatsResponse stats =
        ClauseStatsResponse.of(
            SOLR.query(
                params(options)
                    .set("json", "{\"query\":" + query + "}")
                    .set(ClauseStatsParams.ENABLE, true)));
    Map<String, Long> expected = expectedCounts(root, options);

    assertThat(stats.warnings())
        .as("seed %d: %s", seed, query)
        .allMatch(w -> w.startsWith(Warnings.NON_SCORING_CONTEXT_PREFIX));
    root.visit(
        List.of(),
        true,
        (leaf, scoring) -> {
          long actual = stats.tags().contains(leaf.tag()) ? stats.docCount(leaf.tag()) : 0;
          long wanted = scoring ? expected.get(leaf.tag()) : 0;
          assertThat(actual).as("seed %d, %s in %s", seed, leaf.tag(), query).isEqualTo(wanted);
        });
  }

  private static Map<String, Long> expectedCounts(Bool root, String[] options) {
    Map<String, Long> counts = new LinkedHashMap<>();
    root.visit(
        List.of(),
        true,
        (leaf, scoring) -> {
          String conjunction =
              Stream.concat(
                      Stream.of(root.json()),
                      Stream.concat(leaf.enclosing().stream(), Stream.of(leaf.unboosted())))
                  .collect(Collectors.joining(",", "{\"bool\":{\"must\":[", "]}}"));
          NamedList<Object> response =
              SOLR.query(
                  params(options).set("rows", 0).set("json", "{\"query\":" + conjunction + "}"));
          counts.put(leaf.tag(), Responses.numFound(response));
        });
    return counts;
  }

  private sealed interface Node permits Leaf, Bool {
    String json();
  }

  private record Leaf(String tag, String query, int boost, List<String> enclosing) implements Node {

    @Override
    public String json() {
      String boosted = boost == 1 ? query : "(" + query + ")^" + boost;
      return "{\"tap\":{\"tag\":\"" + tag + "\",\"query\":" + JSONUtil.toJSON(boosted) + "}}";
    }

    String unboosted() {
      return JSONUtil.toJSON(query);
    }
  }

  private record Bool(Map<String, List<Node>> clauses) implements Node {

    static Bool random(Random random, int depth, int[] tags) {
      Map<String, List<Node>> clauses = new LinkedHashMap<>();
      int children = 1 + random.nextInt(4);
      for (int i = 0; i < children; i++) {
        String occur = OCCURS.get(random.nextInt(OCCURS.size()));
        Node child =
            depth < 2 && random.nextInt(3) == 0
                ? random(random, depth + 1, tags)
                : leaf(random, tags);
        clauses.computeIfAbsent(occur, unused -> new ArrayList<>()).add(child);
      }
      if (!clauses.containsKey("should") && !clauses.containsKey("must")) {
        clauses.put("should", new ArrayList<>(List.of(leaf(random, tags))));
      }
      return new Bool(clauses);
    }

    private static Leaf leaf(Random random, int[] tags) {
      return new Leaf(
          "t" + tags[0]++,
          LEAVES.get(random.nextInt(LEAVES.size())),
          1 + random.nextInt(4),
          List.of());
    }

    @Override
    public String json() {
      return clauses.entrySet().stream()
          .map(
              e ->
                  "\""
                      + e.getKey()
                      + "\":"
                      + e.getValue().stream()
                          .map(Node::json)
                          .collect(Collectors.joining(",", "[", "]")))
          .collect(Collectors.joining(",", "{\"bool\":{", "}}"));
    }

    void visit(List<String> enclosing, boolean scoring, BiConsumer<Leaf, Boolean> visitor) {
      clauses.forEach(
          (occur, children) -> {
            boolean childScoring = scoring && (occur.equals("should") || occur.equals("must"));
            children.forEach(
                child -> {
                  switch (child) {
                    case Leaf leaf ->
                        visitor.accept(
                            new Leaf(leaf.tag(), leaf.query(), leaf.boost(), enclosing),
                            childScoring);
                    case Bool bool ->
                        bool.visit(
                            Stream.concat(enclosing.stream(), Stream.of(bool.json())).toList(),
                            childScoring,
                            visitor);
                  }
                });
          });
    }
  }
}
