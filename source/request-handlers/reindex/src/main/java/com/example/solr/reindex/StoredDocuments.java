package com.example.solr.reindex;

import java.util.Collection;
import java.util.Set;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.search.SolrDocumentFetcher;
import org.apache.solr.search.SolrReturnFields;

final class StoredDocuments {

  private static final Set<String> SYSTEM_FIELDS =
      Set.of(
          CommonParams.VERSION_FIELD,
          IndexSchema.ROOT_FIELD_NAME,
          IndexSchema.NEST_PATH_FIELD_NAME);

  private final IndexSchema schema;
  private final SolrDocumentFetcher fetcher;
  private final SolrReturnFields fields = new SolrReturnFields();

  StoredDocuments(IndexSchema schema, SolrDocumentFetcher fetcher) {
    this.schema = schema;
    this.fetcher = fetcher;
  }

  SolrInputDocument read(int globalDoc) {
    return toInput(fetcher.solrDoc(globalDoc, fields));
  }

  SolrInputDocument toInput(SolrDocument stored) {
    SolrInputDocument input = new SolrInputDocument();
    stored.forEach(
        (name, value) -> {
          if (reindexable(name)) {
            if (value instanceof Collection<?> values) {
              values.forEach(v -> input.addField(name, v));
            } else {
              input.addField(name, value);
            }
          }
        });
    return input;
  }

  private boolean reindexable(String name) {
    if (SYSTEM_FIELDS.contains(name)) {
      return false;
    }
    SchemaField field = schema.getFieldOrNull(name);
    return field == null || !schema.isCopyFieldTarget(field);
  }
}
