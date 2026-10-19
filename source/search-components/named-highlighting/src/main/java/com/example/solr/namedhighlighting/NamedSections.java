package com.example.solr.namedhighlighting;

import java.util.Map;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;

/** Moves the per-document named highlights out of a {@code highlighting} section. */
final class NamedSections {

  private NamedSections() {}

  /**
   * Removes each document's {@value NamedHighlightParams#SECTION} entry from {@code highlighting}
   * and returns them keyed by document, in result order. Only a {@link NamedList} value is taken,
   * so a highlighted field that happens to share the name is left alone.
   */
  static NamedList<Object> lift(NamedList<Object> highlighting) {
    NamedList<Object> named = new SimpleOrderedMap<>();
    for (Map.Entry<String, Object> doc : highlighting) {
      if (doc.getValue() instanceof NamedList<?> summary) {
        int at = indexOfSection(summary);
        if (at >= 0) {
          named.add(doc.getKey(), summary.remove(at));
        }
      }
    }
    return named;
  }

  private static int indexOfSection(NamedList<?> summary) {
    for (int at = summary.indexOf(NamedHighlightParams.SECTION, 0);
        at >= 0;
        at = summary.indexOf(NamedHighlightParams.SECTION, at + 1)) {
      if (summary.getVal(at) instanceof NamedList) {
        return at;
      }
    }
    return -1;
  }
}
