package com.example.solr.deployment;

import static com.example.solr.testing.Documents.doc;
import static com.example.solr.testing.Params.params;
import static com.example.solr.testing.Responses.ids;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolr;
import com.example.solr.testing.Responses;
import java.nio.file.Path;
import java.util.List;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Exercises every plugin wired into {@code configs/conf1} end to end. */
class Conf1Test {

  private static EmbeddedSolr solr;

  @BeforeAll
  static void start() throws Exception {
    solr = EmbeddedSolr.start(Path.of(System.getProperty("configs.dir"), "conf1"));
    solr.index(
        List.of(
            doc(
                "id",
                "1",
                "title",
                "Iron Man",
                "body",
                "iron man is best",
                "category",
                "a",
                "num",
                1),
            doc("id", "2", "title", "Dig", "body", "i love to dig iron", "category", "b", "num", 2),
            doc(
                "id",
                "3",
                "title",
                "Both",
                "body",
                "iron man is digging iron",
                "category",
                "a",
                "num",
                3)));
  }

  @AfterAll
  static void stop() throws Exception {
    solr.close();
  }

  @Test
  void hybridTokenizerAnalyzesTitles() {
    assertThat(ids(solr.query(params("q", "title:iron")))).containsExactly("1");
  }

  @Test
  void weakNotExcludesOccurrencesNotDocuments() {
    assertThat(
            ids(solr.query(params("q", "{!weakNot f=body not='iron man'}iron", "sort", "id asc"))))
        .containsExactly("2", "3");
  }

  @Test
  void clauseStatsReportsTaggedClauses() {
    NamedList<Object> response =
        solr.query(
            params(
                "q", "{!bool should=$c1 should=$c2}",
                "c1", "{!tap tag=body.iron v='body:iron'}",
                "c2", "{!tap tag=category v='category:a'}",
                "clauseStats", "true"));

    assertThat(Responses.section(response, "clauseStats", "tags", "body.iron").get("docCount"))
        .isEqualTo(3L);
    assertThat(Responses.section(response, "clauseStats", "tags", "category").get("docCount"))
        .isEqualTo(2L);
  }

  @Test
  void namedHighlightingHighlightsEachNamedClause() {
    NamedList<Object> response =
        solr.query(
            params(
                "q", "{!bool should=$man should=$dig}",
                "man", "{!named name=man}body:man",
                "dig", "{!named name=dig}body:dig",
                "hl", "true",
                "hl.fl", "body",
                "hl.named", "true"));

    assertThat(Responses.section(response, "namedHighlighting", "1", "man").get("body"))
        .isEqualTo(List.of("iron <em>man</em> is best"));
    assertThat(Responses.section(response, "namedHighlighting", "2", "dig").get("body"))
        .isEqualTo(List.of("i love to <em>dig</em> iron"));
    assertThat(Responses.section(response, "namedHighlighting", "3").get("dig")).isNull();
  }

  @Test
  void namesModeListsTheMatchingNames() {
    NamedList<Object> response =
        solr.query(
            params(
                "q", "{!bool should=$man should=$dig}",
                "man", "{!named name=man}body:man",
                "dig", "{!named name=dig}body:dig",
                "hl", "true",
                "hl.named", "true",
                "hl.named.mode", "names",
                "sort", "id asc"));

    assertThat(response.get("namedHighlighting").toString())
        .isEqualTo("{1=[man], 2=[dig], 3=[man]}");
  }
}
