package com.example.solr.dataimport.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.junit.jupiter.api.Test;

class DocumentConverterTest {

  private final DocumentConverter converter =
      new DocumentConverter(Set.of("title_exact")::contains);

  @Test
  void dropsFieldsSolrMaintainsAndTheTargetsCopyFieldDestinations() {
    SolrDocument document =
        document("id", "1", "title", "Shoe", "title_exact", "Shoe", "_version_", 7L, "_root_", "1");

    SolrInputDocument converted = converter.convert(document);

    assertThat(converted.getFieldNames()).containsExactlyInAnyOrder("id", "title");
  }

  @Test
  void keepsLabeledChildrenUnderTheirLabelAndAnonymousChildrenAsChildren() {
    SolrDocument item = document("id", "1-a", "sku", "A", "_nest_path_", "/items#0");
    SolrDocument note = document("id", "1-n", "text", "fragile");
    SolrDocument order = document("id", "1", "items", List.of(item));
    order.addChildDocument(note);

    SolrInputDocument converted = converter.convert(order);

    List<?> items = List.copyOf(converted.getFieldValues("items"));
    assertThat(items).singleElement().isInstanceOf(SolrInputDocument.class);
    assertThat(((SolrInputDocument) items.get(0)).getFieldNames())
        .containsExactlyInAnyOrder("id", "sku");
    assertThat(converted.getChildDocuments())
        .singleElement()
        .satisfies(child -> assertThat(child.getFieldValue("text")).isEqualTo("fragile"));
  }

  private static SolrDocument document(Object... namesAndValues) {
    SolrDocument document = new SolrDocument();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      document.setField((String) namesAndValues[i], namesAndValues[i + 1]);
    }
    return document;
  }
}
