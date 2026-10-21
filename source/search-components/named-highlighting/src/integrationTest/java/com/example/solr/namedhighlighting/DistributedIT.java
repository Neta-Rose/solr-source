package com.example.solr.namedhighlighting;

import static com.example.solr.testing.Documents.doc;
import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolrExtension;
import com.example.solr.testing.SolrCloudExtension;
import com.example.solr.testing.SolrFixture;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Two shards must render the sections one core holding the same documents renders. */
class DistributedIT {

  private static final List<String> COLORS = List.of("red", "blue", "green");
  private static final List<String> BRANDS = List.of("nike", "adidas", "puma", "asics");

  @RegisterExtension
  static final SolrCloudExtension CLOUD = SolrCloudExtension.withConfigSet("namedhighlighting", 2);

  @RegisterExtension
  static final EmbeddedSolrExtension SINGLE =
      EmbeddedSolrExtension.withConfigSet("namedhighlighting");

  @BeforeAll
  static void index() {
    List<SolrInputDocument> docs =
        IntStream.range(0, 200)
            .mapToObj(
                i ->
                    doc(
                        "id",
                        String.format("%03d", i),
                        "title",
                        BRANDS.get(i % BRANDS.size()) + " model " + i,
                        "content",
                        COLORS.get(i % COLORS.size()) + " shoes, " + BRANDS.get(i % 3) + " made"))
            .toList();
    CLOUD.index(docs);
    SINGLE.index(docs);
  }

  private static NamedList<Object> query(SolrFixture solr, boolean singlePass, String mode) {
    ModifiableSolrParams params =
        params(
            "q",
            "{!bool should=$brand should=$color}",
            "brand",
            "{!named name=brand}title:nike content:nike",
            "color",
            "{!named name=color}content:red",
            "sort",
            "id asc",
            "rows",
            "40",
            "hl",
            "true",
            "hl.fl",
            "title,content",
            "distrib.singlePass",
            String.valueOf(singlePass),
            NamedHighlightParams.NAMED,
            "true",
            NamedHighlightParams.MODE,
            mode);
    return solr.query(params);
  }

  @ParameterizedTest(name = "singlePass={0}")
  @ValueSource(booleans = {false, true})
  void sectionsMatchTheSingleCore(boolean singlePass) {
    NamedList<Object> cloud = query(CLOUD, singlePass, "snippets");
    NamedList<Object> single = query(SINGLE, singlePass, "snippets");

    NamedList<?> named = (NamedList<?>) cloud.get(NamedHighlightParams.SECTION);
    assertThat(named.size()).isEqualTo(40);
    assertThat(named.toString())
        .isEqualTo(single.get(NamedHighlightParams.SECTION).toString())
        .contains("<em>nike</em>", "<em>red</em>");
    assertThat(cloud.get("highlighting").toString())
        .isEqualTo(single.get("highlighting").toString())
        .doesNotContain(NamedHighlightParams.SECTION);
  }

  @ParameterizedTest(name = "singlePass={0}")
  @ValueSource(booleans = {false, true})
  void namesMatchTheSingleCore(boolean singlePass) {
    NamedList<Object> cloud = query(CLOUD, singlePass, "names");
    NamedList<Object> single = query(SINGLE, singlePass, "names");

    NamedList<?> named = (NamedList<?>) cloud.get(NamedHighlightParams.SECTION);
    assertThat(named.size()).isEqualTo(40);
    assertThat(named.toString())
        .isEqualTo(single.get(NamedHighlightParams.SECTION).toString())
        .contains("[brand, color]");
    assertThat(cloud.get("highlighting")).isNull();
    assertThat(single.get("highlighting")).isNull();
  }
}
