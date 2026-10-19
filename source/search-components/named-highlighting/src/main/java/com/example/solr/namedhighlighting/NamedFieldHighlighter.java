package com.example.solr.namedhighlighting;

import java.io.IOException;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.search.Matches;
import org.apache.lucene.search.MatchesIterator;
import org.apache.lucene.search.MatchesUtils;
import org.apache.lucene.search.NamedMatches;
import org.apache.lucene.search.uhighlight.FieldHighlighter;
import org.apache.lucene.search.uhighlight.FieldOffsetStrategy;
import org.apache.lucene.search.uhighlight.OffsetsEnum;
import org.apache.lucene.search.uhighlight.Passage;
import org.apache.lucene.search.uhighlight.PassageFormatter;
import org.apache.lucene.search.uhighlight.PassageScorer;

/**
 * Highlights a field once for the whole query, then once per named query found in the same {@link
 * Matches} tree. The stored value, the offsets source and the query's matches are computed once per
 * document; each name only re-walks its own subtree's match positions over the loaded content.
 *
 * <p>Requires {@code WEIGHT_MATCHES}, and the highlighted query wrapped in a {@link
 * MatchesRecordingQuery} that records into {@code lastMatches}.
 */
final class NamedFieldHighlighter extends FieldHighlighter {

  private final Predicate<String> fieldMatcher;
  private final LastMatches lastMatches;

  NamedFieldHighlighter(
      String field,
      FieldOffsetStrategy fieldOffsetStrategy,
      BreakIterator breakIterator,
      PassageScorer passageScorer,
      int maxPassages,
      int maxNoHighlightPassages,
      PassageFormatter passageFormatter,
      Comparator<Passage> passageSortComparator,
      Predicate<String> fieldMatcher,
      LastMatches lastMatches) {
    super(
        field,
        fieldOffsetStrategy,
        breakIterator,
        passageScorer,
        maxPassages,
        maxNoHighlightPassages,
        passageFormatter,
        passageSortComparator);
    this.fieldMatcher = fieldMatcher;
    this.lastMatches = lastMatches;
  }

  /**
   * Returns what {@link FieldHighlighter} returns when no named query has a passage in this field,
   * otherwise a {@link FieldHighlights}.
   */
  @Override
  public Object highlightFieldForDoc(LeafReader reader, int docId, String content)
      throws IOException {
    lastMatches.clear();
    Object highlights = super.highlightFieldForDoc(reader, docId, content);
    Matches matches = lastMatches.take();
    SortedMap<String, List<Matches>> named = matches == null ? null : groupByName(matches, null);
    if (named == null) {
      return highlights;
    }
    SortedMap<String, Object> byName = highlightByName(named, matchedFields(matches), content);
    return byName.isEmpty() ? highlights : new FieldHighlights(highlights, byName);
  }

  private SortedMap<String, Object> highlightByName(
      SortedMap<String, List<Matches>> named, List<String> fields, String content)
      throws IOException {
    SortedMap<String, Object> byName = new TreeMap<>();
    for (Map.Entry<String, List<Matches>> entry : named.entrySet()) {
      Passage[] passages;
      try (OffsetsEnum offsets = offsetsOf(union(entry.getValue()), fields)) {
        passages = highlightOffsetsEnums(offsets);
      }
      if (passages.length > 0) {
        byName.put(entry.getKey(), passageFormatter.format(passages, content));
      }
    }
    return byName;
  }

  private static Matches union(List<Matches> matches) {
    return matches.size() == 1 ? matches.getFirst() : MatchesUtils.fromSubMatches(matches);
  }

  /** The fields of the whole query's matches that highlight into this field. */
  private List<String> matchedFields(Matches matches) {
    List<String> fields = new ArrayList<>(1);
    for (String matchedField : matches) {
      if (fieldMatcher.test(matchedField)) {
        fields.add(matchedField);
      }
    }
    return fields;
  }

  /** Mirrors {@code FieldOffsetStrategy.createOffsetsEnumsWeightMatcher} for one subtree. */
  private static OffsetsEnum offsetsOf(Matches matches, List<String> fields) throws IOException {
    List<OffsetsEnum> offsets = new ArrayList<>(fields.size());
    for (String matchedField : fields) {
      MatchesIterator iterator = matches.getMatches(matchedField);
      if (iterator != null) {
        offsets.add(new OffsetsEnum.OfMatchesIteratorWithSubs(iterator));
      }
    }
    return switch (offsets.size()) {
      case 0 -> OffsetsEnum.EMPTY;
      case 1 -> offsets.getFirst();
      default -> new OffsetsEnum.MultiOffsetsEnum(offsets);
    };
  }

  /**
   * Collects every {@link NamedMatches} in the tree, nested ones included, grouped by name so that
   * clauses sharing a name highlight as one. Allocates nothing when the tree holds no name.
   */
  private static SortedMap<String, List<Matches>> groupByName(
      Matches matches, SortedMap<String, List<Matches>> groups) {
    SortedMap<String, List<Matches>> grouped = groups;
    if (matches instanceof NamedMatches named) {
      if (grouped == null) {
        grouped = new TreeMap<>();
      }
      grouped.computeIfAbsent(named.getName(), unused -> new ArrayList<>(1)).add(named);
    }
    for (Matches sub : matches.getSubMatches()) {
      grouped = groupByName(sub, grouped);
    }
    return grouped;
  }
}
