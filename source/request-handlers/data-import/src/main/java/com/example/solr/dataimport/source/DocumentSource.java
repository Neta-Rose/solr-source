package com.example.solr.dataimport.source;

import java.io.Closeable;
import java.util.List;
import org.apache.solr.common.SolrInputDocument;

/** A source split into partitions, each read independently by one reader thread. */
public interface DocumentSource extends Closeable {

  List<Partition> partitions() throws InterruptedException;

  long expected() throws InterruptedException;

  interface Partition {

    void read(PageConsumer consumer) throws InterruptedException;
  }

  @FunctionalInterface
  interface PageConsumer {

    /** Returns {@code false} when the reader should stop. */
    boolean accept(List<SolrInputDocument> page) throws InterruptedException;
  }
}
