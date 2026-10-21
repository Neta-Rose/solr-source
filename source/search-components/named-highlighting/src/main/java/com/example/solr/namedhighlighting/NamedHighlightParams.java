package com.example.solr.namedhighlighting;

import org.apache.solr.common.params.HighlightParams;
import org.apache.solr.common.params.SolrParams;

/** The {@code hl.named} request parameters and the response section they fill. */
public final class NamedHighlightParams {

  public static final String NAMED = "hl.named";
  public static final String MODE = "hl.named.mode";
  public static final String SECTION = "namedHighlighting";

  private NamedHighlightParams() {}

  public static boolean enabled(SolrParams params) {
    return params.getBool(NAMED, false);
  }

  /** Whether this request highlights by name, the only case in which names are kept. */
  public static boolean requested(SolrParams params) {
    return enabled(params) && params.getBool(HighlightParams.HIGHLIGHT, false);
  }
}
