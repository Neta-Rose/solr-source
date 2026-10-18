package com.example.solr.testing;

import java.util.List;
import org.apache.solr.common.SolrDocumentList;
import org.apache.solr.common.util.NamedList;

/** Read access to the parts of a query response that tests assert on. */
public final class Responses {

  private Responses() {}

  public static SolrDocumentList documents(NamedList<Object> response) {
    return (SolrDocumentList) response.get("response");
  }

  public static List<String> ids(NamedList<Object> response) {
    return documents(response).stream()
        .map(doc -> String.valueOf(doc.getFieldValue("id")))
        .toList();
  }

  public static long numFound(NamedList<Object> response) {
    return documents(response).getNumFound();
  }

  @SuppressWarnings("unchecked")
  public static NamedList<Object> section(NamedList<Object> response, String... path) {
    NamedList<Object> section = response;
    for (String name : path) {
      section = (NamedList<Object>) section.get(name);
    }
    return section;
  }
}
