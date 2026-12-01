package com.example.solr.dataimport.target;

import java.io.Closeable;
import java.util.List;
import org.apache.solr.common.SolrInputDocument;

/** Implementations own retries and record the documents that could not be written. */
public interface DocumentTarget extends Closeable {

  void clean();

  void write(List<SolrInputDocument> batch) throws InterruptedException;

  void commit();
}
