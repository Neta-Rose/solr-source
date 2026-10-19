package com.example.solr.weaknot;

import static com.example.solr.testing.Documents.doc;
import static com.example.solr.testing.Params.params;
import static com.example.solr.testing.Responses.ids;
import static com.example.solr.testing.Responses.numFound;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.testing.EmbeddedSolrExtension;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WeakNotQParserIT {

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR = EmbeddedSolrExtension.withConfigSet("weaknot");

  @BeforeAll
  static void index() {
    SOLR.index(
        IntStream.range(0, 1_500)
            .mapToObj(i -> doc("id", "many" + i, "group", "many", "content", "iron w" + i))
            .toList());
    SOLR.index(
        List.of(
            doc("id", "90", "group", "stop", "content_stop", "man of steel flies"),
            doc("id", "91", "group", "stop", "content_stop", "man steel"),
            doc("id", "92", "group", "stop", "content_stop", "man of steel and a man")));
    SOLR.index(
        List.of(
            doc("id", "1", "group", "core", "content", "iron man is best"),
            doc("id", "2", "group", "core", "content", "i love to dig iron"),
            doc("id", "3", "group", "core", "content", "iron man is digging iron"),
            doc("id", "10", "group", "plain", "content", "iron man is best"),
            doc("id", "11", "group", "plain", "content", "no metal here"),
            doc("id", "20", "group", "multi", "content", "iron man saves the day"),
            doc("id", "21", "group", "multi", "content", "white iron ore deposit"),
            doc("id", "22", "group", "multi", "content", "the iron shield of doom"),
            doc("id", "23", "group", "multi", "content", "pure iron ingot for sale"),
            doc(
                "id",
                "24",
                "group",
                "multi",
                "content",
                "iron man wears a white iron plated iron shield"),
            doc(
                "id", "25",
                "group", "multi",
                "content", "iron man wears a white iron plated iron shield and carries extra iron"),
            doc("id", "50", "group", "slop", "content", "iron heavy man suit"),
            doc("id", "70", "group", "before", "content", "the extra iron plated iron man suit"),
            doc("id", "80", "group", "after", "content", "the iron man suit plated iron"),
            doc("id", "30", "group", "wildcard", "content_ws", "iron m3n is strong"),
            doc("id", "31", "group", "wildcard", "content_ws", "iron m3n and also iron ore"),
            doc("id", "32", "group", "wildcard", "content_ws", "iron man plain text"),
            doc("id", "40", "group", "wildcardStar", "content_ws", "iron mechanical suit"),
            doc(
                "id",
                "41",
                "group",
                "wildcardStar",
                "content_ws",
                "iron mechanical suit and iron plating")));
  }

  private static List<String> search(String q, String group) {
    return ids(SOLR.query(params("q", q, "fq", "group:" + group, "sort", "id asc")));
  }

  @Test
  void dropsOnlyTheOccurrencesInsideTheExcludedPhrase() {
    assertThat(search("{!weakNot f=content not='iron man'}iron", "core")).containsExactly("2", "3");
  }

  @Test
  void withoutExclusionsBehavesLikeAPlainTermQuery() {
    assertThat(search("{!weakNot f=content}iron", "plain")).containsExactly("10");
  }

  @Test
  void combinesSeveralExclusions() {
    assertThat(
            search(
                "{!weakNot f=content not='iron man' not='white iron' not='iron shield'}iron",
                "multi"))
        .containsExactly("23", "25");
  }

  @Test
  void singleCharacterWildcardInAnExclusion() {
    assertThat(search("{!weakNot f=content_ws not='iron m?n'}iron", "wildcard"))
        .containsExactly("31");
  }

  @Test
  void multiCharacterWildcardInAnExclusion() {
    assertThat(search("{!weakNot f=content_ws not='iron m*'}iron", "wildcardStar"))
        .containsExactly("41");
  }

  @ParameterizedTest
  @CsvSource({"0, 50", "1, ''"})
  void slopLetsTheExclusionSpanAGap(int slop, String expected) {
    assertThat(search("{!weakNot f=content not='iron man' slop=" + slop + "}iron", "slop"))
        .isEqualTo(expected.isEmpty() ? List.of() : List.of(expected));
  }

  @ParameterizedTest
  @CsvSource({"before=0, 70", "before=1, 70", "before=2, ''", "after=5, 70"})
  void beforeSwallowsOccurrencesPrecedingTheExclusion(String distance, String expected) {
    assertThat(search("{!weakNot f=content not='iron man' " + distance + "}iron", "before"))
        .isEqualTo(expected.isEmpty() ? List.of() : List.of(expected));
  }

  @ParameterizedTest
  @CsvSource({"after=0, 80", "after=2, 80", "after=3, ''", "before=5, 80"})
  void afterSwallowsOccurrencesFollowingTheExclusion(String distance, String expected) {
    assertThat(search("{!weakNot f=content not='iron man' " + distance + "}iron", "after"))
        .isEqualTo(expected.isEmpty() ? List.of() : List.of(expected));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{!weakNot f=doesNotExist}iron",
        "{!weakNot f=content}",
        "{!weakNot f=content before=-1}iron"
      })
  void rejectsInvalidRequestsAsBadRequest(String q) {
    assertThatThrownBy(() -> SOLR.query(params("q", q)))
        .isInstanceOfSatisfying(
            SolrException.class,
            e -> assertThat(e.code()).isEqualTo(SolrException.ErrorCode.BAD_REQUEST.code));
  }

  @Test
  void stopwordsInsideAPhraseKeepTheirPosition() {
    assertThat(search("{!weakNot f=content_stop}man of steel", "stop")).containsExactly("90", "92");
  }

  @Test
  void stopwordsInsideAnExclusionKeepTheirPosition() {
    assertThat(search("{!weakNot f=content_stop not='man of steel'}man", "stop"))
        .containsExactly("91", "92");
  }

  @Test
  void aWildcardWithinTheClauseLimitIsExpanded() {
    assertThat(
            numFound(
                SOLR.query(
                    params("q", "{!weakNot f=content not='iron w1*'}iron", "fq", "group:many"))))
        .isEqualTo(1_500 - 611);
  }

  @Test
  void aWildcardBeyondTheClauseLimitIsABadRequest() {
    assertThatThrownBy(() -> SOLR.query(params("q", "{!weakNot f=content not='iron w*'}iron")))
        .isInstanceOfSatisfying(
            SolrException.class,
            e -> {
              assertThat(e.code()).isEqualTo(SolrException.ErrorCode.BAD_REQUEST.code);
              assertThat(e.getMessage()).contains("wildcards expand to more than 1024 terms");
            });
  }
}
