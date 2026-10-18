package com.example.solr.testing;

import org.apache.solr.common.params.ModifiableSolrParams;

/** Builds request parameters from alternating names and values; repeated names accumulate. */
public final class Params {

  private Params() {}

  public static ModifiableSolrParams params(String... namesAndValues) {
    if (namesAndValues.length % 2 != 0) {
      throw new IllegalArgumentException("expected name/value pairs");
    }
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      params.add(namesAndValues[i], namesAndValues[i + 1]);
    }
    return params;
  }
}
