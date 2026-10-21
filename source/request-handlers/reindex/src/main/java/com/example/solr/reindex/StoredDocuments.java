package com.example.solr.reindex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.lucene.codecs.StoredFieldsReader;
import org.apache.lucene.document.DocumentStoredFieldVisitor;
import org.apache.lucene.index.CodecReader;
import org.apache.lucene.index.FieldInfo;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.index.ReaderUtil;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.response.DocsStreamer;
import org.apache.solr.schema.IndexSchema;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.search.DocValuesIteratorCache;
import org.apache.solr.search.SolrDocumentFetcher;
import org.apache.solr.search.SolrIndexSearcher;
import org.apache.solr.search.SolrReturnFields;

final class StoredDocuments {

  private static final Set<String> SYSTEM_FIELDS =
      Set.of(
          CommonParams.VERSION_FIELD,
          IndexSchema.ROOT_FIELD_NAME,
          IndexSchema.NEST_PATH_FIELD_NAME);

  private final SolrIndexSearcher searcher;
  private final IndexSchema schema;
  private final SolrDocumentFetcher fetcher;
  private final Set<String> docValueFields;
  private final SolrReturnFields everything = new SolrReturnFields();

  StoredDocuments(SolrIndexSearcher searcher) {
    this.searcher = searcher;
    this.schema = searcher.getSchema();
    this.fetcher = searcher.getDocFetcher();
    Set<String> fields = new HashSet<>(fetcher.getNonStoredDVs(true));
    fields.removeIf(name -> !reindexable(name));
    this.docValueFields = Set.copyOf(fields);
  }

  record Versioned(SolrInputDocument document, long version) {}

  List<Versioned> read(int[] ascendingDocs) throws IOException {
    List<LeafReaderContext> raw = searcher.getRawReader().leaves();
    List<LeafReaderContext> uninverted = searcher.getIndexReader().leaves();
    DocValuesIteratorCache iterators = new DocValuesIteratorCache(searcher, false);
    List<Versioned> page = new ArrayList<>(ascendingDocs.length);
    int current = -1;
    StoredFieldsReader stored = null;
    NumericDocValues versions = null;
    for (int doc : ascendingDocs) {
      int ord = ReaderUtil.subIndex(doc, raw);
      LeafReaderContext leaf = raw.get(ord);
      if (ord != current) {
        current = ord;
        stored = ((CodecReader) leaf.reader()).getFieldsReader().getMergeInstance();
        versions = uninverted.get(ord).reader().getNumericDocValues(CommonParams.VERSION_FIELD);
      }
      int local = doc - leaf.docBase;
      Visitor visitor = new Visitor();
      stored.document(local, visitor);
      SolrDocument document =
          DocsStreamer.convertLuceneDocToSolrDoc(visitor.getDocument(), schema, everything);
      if (!docValueFields.isEmpty()) {
        fetcher.decorateDocValueFields(document, doc, docValueFields, iterators);
      }
      long version = versions != null && versions.advanceExact(local) ? versions.longValue() : 0L;
      page.add(new Versioned(toInput(document), version));
    }
    return page;
  }

  private SolrInputDocument toInput(SolrDocument stored) {
    SolrInputDocument input = new SolrInputDocument();
    stored.forEach(
        (name, value) -> {
          if (value instanceof Collection<?> values) {
            values.forEach(v -> input.addField(name, v));
          } else {
            input.addField(name, value);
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

  private final class Visitor extends DocumentStoredFieldVisitor {

    @Override
    public Status needsField(FieldInfo fieldInfo) {
      return reindexable(fieldInfo.name) ? Status.YES : Status.NO;
    }
  }
}
