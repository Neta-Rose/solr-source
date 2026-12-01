package com.example.solr.dataimport.document;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.schema.IndexSchema;

/**
 * Drops fields Solr maintains itself and the target's copyField destinations, which the target
 * fills again from their sources.
 */
public final class DocumentConverter {

  static final Set<String> SYSTEM_FIELDS =
      Set.of(
          CommonParams.VERSION_FIELD,
          IndexSchema.ROOT_FIELD_NAME,
          IndexSchema.NEST_PATH_FIELD_NAME,
          IndexSchema.NEST_PARENT_FIELD_NAME);

  private final Predicate<String> isDerivedField;

  public DocumentConverter(Predicate<String> isDerivedField) {
    this.isDerivedField = isDerivedField;
  }

  public static DocumentConverter forTarget(IndexSchema target) {
    return new DocumentConverter(
        name -> target.getFieldOrNull(name) != null && !target.getCopySources(name).isEmpty());
  }

  public SolrInputDocument convert(SolrDocument document) {
    SolrInputDocument input = new SolrInputDocument();
    document.forEach(
        (name, value) -> {
          if (!SYSTEM_FIELDS.contains(name) && !isDerivedField.test(name)) {
            input.setField(name, inputValue(value));
          }
        });
    if (document.hasChildDocuments()) {
      document.getChildDocuments().forEach(child -> input.addChildDocument(convert(child)));
    }
    return input;
  }

  private Object inputValue(Object value) {
    if (value instanceof SolrDocument child) {
      return convert(child);
    }
    if (value instanceof Collection<?> values) {
      return values.stream().map(this::inputValue).collect(Collectors.toCollection(ArrayList::new));
    }
    return value;
  }
}
