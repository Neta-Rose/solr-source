package com.example.solr.reindex;

record Secret(String value) {

  @Override
  public String toString() {
    return "Secret[****]";
  }
}
