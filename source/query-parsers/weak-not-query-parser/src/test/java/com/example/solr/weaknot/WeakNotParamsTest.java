package com.example.solr.weaknot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.solr.common.params.MapSolrParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.search.SyntaxError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WeakNotParamsTest {

  private static final SolrParams NO_REQUEST_PARAMS = SolrParams.of();

  @Test
  void readsEveryLocalParam() throws SyntaxError {
    SolrParams local = local("f", "content", "slop", "1", "before", "2", "after", "3");

    WeakNotParams params = WeakNotParams.parse("iron", local, NO_REQUEST_PARAMS);

    assertThat(params).isEqualTo(new WeakNotParams("content", "iron", List.of(), 1, 2, 3));
  }

  @Test
  void fallsBackToTheDefaultField() throws SyntaxError {
    assertThat(WeakNotParams.parse("iron", null, SolrParams.of("df", "body")).field())
        .isEqualTo("body");
  }

  @Test
  void collectsRepeatedNotPhrasesAndDropsBlankOnes() throws SyntaxError {
    ModifiableSolrParams local = new ModifiableSolrParams();
    local.set("f", "content");
    local.add("not", "iron man", " ", "white iron");

    assertThat(WeakNotParams.parse("iron", local, NO_REQUEST_PARAMS).excludes())
        .containsExactly("iron man", "white iron");
  }

  @Test
  void rejectsAMissingField() {
    assertThatThrownBy(() -> WeakNotParams.parse("iron", null, NO_REQUEST_PARAMS))
        .isInstanceOf(SyntaxError.class)
        .hasMessageContaining("no field");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  "})
  void rejectsMissingQueryText(String text) {
    assertThatThrownBy(
            () -> WeakNotParams.parse(text, SolrParams.of("f", "content"), NO_REQUEST_PARAMS))
        .isInstanceOf(SyntaxError.class)
        .hasMessageContaining("no query text");
  }

  @ParameterizedTest
  @ValueSource(strings = {"slop", "before", "after"})
  void rejectsNegativeDistances(String name) {
    assertThatThrownBy(
            () -> WeakNotParams.parse("iron", local("f", "content", name, "-1"), NO_REQUEST_PARAMS))
        .isInstanceOf(SyntaxError.class)
        .hasMessageContaining(name);
  }

  private static SolrParams local(String... namesAndValues) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      map.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return new MapSolrParams(map);
  }
}
