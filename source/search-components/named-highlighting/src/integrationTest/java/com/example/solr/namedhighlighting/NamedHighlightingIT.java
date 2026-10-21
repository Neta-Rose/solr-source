package com.example.solr.namedhighlighting;

import static com.example.solr.testing.Documents.doc;
import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.solr.testing.EmbeddedSolrExtension;
import com.example.solr.testing.Responses;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class NamedHighlightingIT {

  @RegisterExtension
  static final EmbeddedSolrExtension SOLR =
      EmbeddedSolrExtension.withConfigSet("namedhighlighting");

  @BeforeAll
  static void index() {
    SOLR.index(
        List.of(
            doc(
                "id", "1",
                "title", "Nike Air Max",
                "content", "Red running shoes by Nike. Light and fast.",
                "category", "shoes"),
            doc(
                "id", "2",
                "title", "Adidas Ultraboost",
                "content", "Red and white trainers.",
                "category", "shoes"),
            doc(
                "id", "3",
                "title", "Nike Windrunner",
                "content", "A blue jacket.",
                "category", "jackets")));
  }

  private static ModifiableSolrParams brandAndColor(String... extra) {
    ModifiableSolrParams params =
        params(
            "q", "{!bool should=$brand should=$color}",
            "brand", "{!named name=brand v=$brandQ}",
            "brandQ", "title:nike content:nike",
            "color", "{!named name=color}content:red",
            "hl", "true",
            "hl.fl", "title,content",
            "hl.requireFieldMatch", "true",
            "sort", "id asc",
            "fl", "id,score");
    params.add(params(extra));
    return params;
  }

  private static Map<String, Object> named(NamedList<Object> response, String... path) {
    String[] full = new String[path.length + 1];
    full[0] = NamedHighlightParams.SECTION;
    System.arraycopy(path, 0, full, 1, path.length);
    Map<String, Object> section = new LinkedHashMap<>();
    Responses.section(response, full)
        .forEach(entry -> section.put(entry.getKey(), entry.getValue()));
    return section;
  }

  @Nested
  class Response {

    @Test
    void eachNameHasItsOwnSnippetsPerField() {
      NamedList<Object> response = SOLR.query(brandAndColor(NamedHighlightParams.NAMED, "true"));

      assertThat(named(response, "1", "brand"))
          .containsOnly(
              Map.entry("title", List.of("<em>Nike</em> Air Max")),
              Map.entry("content", List.of("Red running shoes by <em>Nike</em>. Light and fast.")));
      assertThat(named(response, "1", "color"))
          .containsOnly(
              Map.entry("content", List.of("<em>Red</em> running shoes by Nike. Light and fast.")));
      assertThat(named(response, "2")).containsOnlyKeys("color");
      assertThat(named(response, "3")).containsOnlyKeys("brand");
    }

    @Test
    void highlightingIsExactlyTheStockSection() {
      NamedList<Object> withNames = SOLR.query(brandAndColor(NamedHighlightParams.NAMED, "true"));
      NamedList<Object> stock = SOLR.query(brandAndColor());

      assertThat(withNames.get("highlighting").toString())
          .isEqualTo(stock.get("highlighting").toString());
      assertThat(stock.get(NamedHighlightParams.SECTION)).isNull();
    }

    @Test
    void documentsWithoutNamedHighlightsAreAbsent() {
      NamedList<Object> response =
          SOLR.query(
              params(
                  "q",
                  "{!bool should=$brand should=$any}",
                  "brand",
                  "{!named name=brand}title:nike",
                  "any",
                  "category:shoes",
                  "hl",
                  "true",
                  "hl.fl",
                  "title",
                  NamedHighlightParams.NAMED,
                  "true"));

      assertThat(named(response)).containsOnlyKeys("1", "3");
    }

    @Test
    void withoutFieldMatchANameHighlightsItsTermsInEveryField() {
      NamedList<Object> response =
          SOLR.query(
              params(
                  "q",
                  "{!named name=brand}title:nike",
                  "hl",
                  "true",
                  "hl.fl",
                  "title,content",
                  NamedHighlightParams.NAMED,
                  "true"));

      assertThat(named(response, "1", "brand")).containsOnlyKeys("title", "content");
    }

    @Test
    void nestedNamesAndInnerParsers() {
      NamedList<Object> response =
          SOLR.query(
              params(
                  "q",
                  "{!named name=all v=$inner}",
                  "inner",
                  "{!named name=model v=$edismax}",
                  "edismax",
                  "{!edismax qf=title v=$words}",
                  "words",
                  "air max",
                  "hl",
                  "true",
                  "hl.fl",
                  "title",
                  NamedHighlightParams.NAMED,
                  "true"));

      assertThat(named(response, "1")).containsOnlyKeys("all", "model");
      assertThat(named(response, "1", "model").get("title"))
          .isEqualTo(named(response, "1", "all").get("title"))
          .isEqualTo(List.of("Nike <em>Air</em> <em>Max</em>"));
    }

    @Test
    void jsonQueryDsl() {
      NamedList<Object> response =
          SOLR.query(
              params(
                  "json",
                  """
                  {"query": {"bool": {"should": [
                    {"named": {"name": "brand", "query": "title:nike"}},
                    {"named": {"name": "model", "query": "title:\\"air max\\""}}
                  ]}}}
                  """,
                  "hl",
                  "true",
                  "hl.fl",
                  "title",
                  NamedHighlightParams.NAMED,
                  "true"));

      assertThat(named(response, "1", "model").get("title"))
          .isEqualTo(List.of("Nike <em>Air Max</em>"));
    }
  }

  @Nested
  class Names {

    private static ModifiableSolrParams names(String... extra) {
      ModifiableSolrParams params =
          params(
              "hl",
              "true",
              NamedHighlightParams.NAMED,
              "true",
              NamedHighlightParams.MODE,
              "names",
              "sort",
              "id asc");
      params.add(params(extra));
      return params;
    }

    @Test
    void eachDocumentListsTheNamesThatMatchIt() {
      NamedList<Object> response =
          SOLR.query(
              brandAndColor(
                  NamedHighlightParams.MODE, "names", NamedHighlightParams.NAMED, "true"));

      assertThat(named(response))
          .containsExactly(
              Map.entry("1", List.of("brand", "color")),
              Map.entry("2", List.of("color")),
              Map.entry("3", List.of("brand")));
      assertThat(response.get("highlighting")).isNull();
    }

    @Test
    void clausesWithoutPositionsReportTheirNames() {
      NamedList<Object> response =
          SOLR.query(
              names(
                  "q", "{!bool must=$all should=$category should=$range}",
                  "all", "{!named name=all}*:*",
                  "category", "{!named name=category}category:shoes",
                  "range", "{!named name=range}id:[1 TO 2]"));

      assertThat(named(response))
          .containsExactly(
              Map.entry("1", List.of("all", "category", "range")),
              Map.entry("2", List.of("all", "category", "range")),
              Map.entry("3", List.of("all")));
    }

    @Test
    void sharedNestedAndExcludedNames() {
      NamedList<Object> response =
          SOLR.query(
              names(
                  "q", "{!bool should=$outer must_not=$excluded}",
                  "outer", "{!named name=outer v=$inner}",
                  "inner", "{!bool should=$a should=$b}",
                  "a", "{!named name=shared}title:nike",
                  "b", "{!named name=shared}content:red",
                  "excluded", "{!named name=excluded}title:windrunner"));

      assertThat(named(response))
          .containsExactly(
              Map.entry("1", List.of("outer", "shared")),
              Map.entry("2", List.of("outer", "shared")));
    }

    @Test
    void documentsMatchingNoNameAreAbsent() {
      NamedList<Object> response =
          SOLR.query(
              names(
                  "q", "{!bool should=$brand should=$any}",
                  "brand", "{!named name=brand}title:nike",
                  "any", "category:shoes"));

      assertThat(named(response)).containsOnlyKeys("1", "3");
    }

    @Test
    void theHighlightQueryNamesTheMatches() {
      NamedList<Object> response =
          SOLR.query(names("q", "category:shoes", "hl.q", "{!named name=brand}title:nike"));

      assertThat(named(response)).containsExactly(Map.entry("1", List.of("brand")));
    }

    @Test
    void needsNoUnifiedHighlighterSettings() {
      NamedList<Object> response =
          SOLR.query(
              names(
                  "q", "{!named name=brand}title:nike",
                  "hl.method", "original",
                  "hl.weightMatches", "false"));

      assertThat(named(response)).containsOnlyKeys("1", "3");
    }
  }

  @Nested
  class Search {

    @ParameterizedTest(name = "hl={0} hl.named={1}")
    @CsvSource({"false, true", "true, false"})
    void namesExistOnlyWhenHighlightingByName(String hl, String named) {
      NamedList<Object> response =
          SOLR.query(
              params(
                  "q",
                  "{!named name=brand}title:nike",
                  "debugQuery",
                  "true",
                  "hl",
                  hl,
                  NamedHighlightParams.NAMED,
                  named));

      assertThat(Responses.section(response, "debug").get("parsedquery")).isEqualTo("title:nike");
    }

    @Test
    void namesWrapTheInnerQueryWhenHighlightingByName() {
      NamedList<Object> response =
          SOLR.query(
              params(
                  "q",
                  "{!named name=brand}title:nike",
                  "debugQuery",
                  "true",
                  "hl",
                  "true",
                  NamedHighlightParams.NAMED,
                  "true"));

      assertThat((String) Responses.section(response, "debug").get("parsedquery"))
          .contains("NamedQuery(brand,title:nike)");
    }

    @Test
    void namingNeverChangesMatchesOrScores() {
      List<SolrDocument> named =
          Responses.documents(SOLR.query(brandAndColor(NamedHighlightParams.NAMED, "true")));
      List<SolrDocument> plain =
          Responses.documents(
              SOLR.query(
                  params(
                      "q",
                      "{!bool should=$brand should=$color}",
                      "brand",
                      "title:nike content:nike",
                      "color",
                      "content:red",
                      "sort",
                      "id asc",
                      "fl",
                      "id,score")));

      assertThat(named).hasSameSizeAs(plain);
      for (int i = 0; i < plain.size(); i++) {
        assertThat(named.get(i).getFieldValue("id")).isEqualTo(plain.get(i).getFieldValue("id"));
        assertThat(named.get(i).getFieldValue("score"))
            .isEqualTo(plain.get(i).getFieldValue("score"));
      }
    }
  }

  @Nested
  class Errors {

    private static void assertBadRequest(ModifiableSolrParams params) {
      assertThatThrownBy(() -> SOLR.query(params))
          .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(400));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hl.weightMatches", "hl.usePhraseHighlighter", "hl.highlightMultiTerm"})
    void namedHighlightingWithoutWeightMatches(String switchedOff) {
      assertBadRequest(brandAndColor(NamedHighlightParams.NAMED, "true", switchedOff, "false"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"original", "fastVector"})
    void namedHighlightingWithAnotherHighlighter(String method) {
      assertBadRequest(brandAndColor(NamedHighlightParams.NAMED, "true", "hl.method", method));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{!named}title:nike", "{!named name=' '}title:nike", "{!named name=x}"})
    void malformedNamedQuery(String query) {
      assertBadRequest(params("q", query));
    }

    @Test
    void unknownMode() {
      assertBadRequest(
          brandAndColor(NamedHighlightParams.NAMED, "true", NamedHighlightParams.MODE, "terms"));
    }

    @Test
    void otherHighlightersStillWorkWhenNamesAreNotRequested() {
      NamedList<Object> response = SOLR.query(brandAndColor("hl.method", "original"));

      assertThat(Responses.section(response, "highlighting", "1").get("title"))
          .isEqualTo(List.of("<em>Nike</em> Air Max"));
    }
  }
}
