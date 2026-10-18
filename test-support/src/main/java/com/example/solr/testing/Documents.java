package com.example.solr.testing;

import org.apache.solr.common.SolrInputDocument;

/** Builds input documents from alternating field names and values. */
public final class Documents {

  private Documents() {}

  public static SolrInputDocument doc(Object... fieldsAndValues) {
    if (fieldsAndValues.length % 2 != 0) {
      throw new IllegalArgumentException("expected field/value pairs");
    }
    SolrInputDocument doc = new SolrInputDocument();
    for (int i = 0; i < fieldsAndValues.length; i += 2) {
      doc.addField(String.valueOf(fieldsAndValues[i]), fieldsAndValues[i + 1]);
    }
    return doc;
  }
}
