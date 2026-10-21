package com.example.solr.namedhighlighting;

import java.util.Arrays;
import java.util.Locale;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.SolrParams;

/** What {@code hl.named=true} returns for each document, chosen by {@code hl.named.mode}. */
public enum NamedHighlightMode {

  /** Each name's snippets per field, next to the stock {@code highlighting} section. */
  SNIPPETS,

  /**
   * Only the names whose clauses match, read from the query's {@code Matches}: no stored value is
   * loaded or analyzed and no snippet is built, so {@code highlighting} is not computed.
   */
  NAMES;

  static NamedHighlightMode of(SolrParams params) {
    String mode = params.get(NamedHighlightParams.MODE, "snippets");
    try {
      return valueOf(mode.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST,
          NamedHighlightParams.MODE
              + " must be one of "
              + Arrays.toString(values()).toLowerCase(Locale.ROOT)
              + ", got: "
              + mode,
          e);
    }
  }
}
