package com.example.solr.namedhighlighting;

import java.io.IOException;
import java.text.BreakIterator;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.IntStream;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.uhighlight.FieldHighlighter;
import org.apache.lucene.search.uhighlight.FieldOffsetStrategy;
import org.apache.lucene.search.uhighlight.Passage;
import org.apache.lucene.search.uhighlight.PassageFormatter;
import org.apache.lucene.search.uhighlight.PassageScorer;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.HighlightParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;
import org.apache.solr.highlight.UnifiedSolrHighlighter;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.DocList;
import org.apache.solr.search.SolrIndexSearcher;

/**
 * {@link UnifiedSolrHighlighter} that, with {@code hl.named=true}, also highlights each {@code
 * {!named}} query on its own, or in {@link NamedHighlightMode#NAMES} mode only reports which names
 * match. Every document's summary then carries a {@value NamedHighlightParams#SECTION} entry of
 * {@code name -> field -> snippets}, which {@link NamedHighlightComponent} lifts into a response
 * section of its own. With {@code hl.named=false} this is {@link UnifiedSolrHighlighter},
 * unchanged.
 */
public final class NamedUnifiedSolrHighlighter extends UnifiedSolrHighlighter {

  @Override
  public NamedList<Object> doHighlighting(
      DocList docs, Query query, SolrQueryRequest req, String[] defaultFields) throws IOException {
    SolrParams params = req.getParams();
    if (!NamedHighlightParams.enabled(params) || !isHighlightingEnabled(params)) {
      return super.doHighlighting(docs, query, req, defaultFields);
    }
    int[] docIds = toDocIDs(docs);
    String[] keys = getUniqueKeys(req.getSearcher(), docIds);
    String[] fields = getHighlightFields(query, req, defaultFields);
    if (fields.length == 0) {
      return encodeSnippets(keys, fields, Map.of());
    }
    int[] maxPassages =
        Arrays.stream(fields)
            .mapToInt(field -> params.getFieldInt(field, HighlightParams.SNIPPETS, 1))
            .toArray();
    return encode(
        keys, fields, new NamedHighlighter(req).highlight(fields, query, docIds, maxPassages));
  }

  /**
   * For {@link NamedHighlightMode#NAMES}: by unique key, the names of {@code clauses} that match
   * each document. A document matching no name is absent, and its unique key is never loaded.
   */
  public NamedList<Object> matchedNames(DocList docs, NamedClauses clauses, SolrQueryRequest req)
      throws IOException {
    SolrIndexSearcher searcher = req.getSearcher();
    int[] docIds = toDocIDs(docs);
    List<List<String>> names = MatchedNames.of(searcher, clauses.byName(), docIds);
    int[] named = IntStream.range(0, docIds.length).filter(i -> !names.get(i).isEmpty()).toArray();
    String[] keys = getUniqueKeys(searcher, Arrays.stream(named).map(i -> docIds[i]).toArray());
    NamedList<Object> byDocument = new SimpleOrderedMap<>();
    for (int i = 0; i < named.length; i++) {
      byDocument.add(keys[i], names.get(named[i]));
    }
    return byDocument;
  }

  private static NamedList<Object> encode(
      String[] keys, String[] fields, Map<String, Object[]> highlights) {
    NamedList<Object> list = new SimpleOrderedMap<>();
    for (int doc = 0; doc < keys.length; doc++) {
      NamedList<Object> summary = new SimpleOrderedMap<>();
      SortedMap<String, NamedList<Object>> byName = null;
      for (String field : fields) {
        Object highlight = highlights.get(field)[doc];
        if (highlight instanceof FieldHighlights named) {
          addSnippets(summary, field, named.highlights());
          byName = addNamed(byName, field, named.byName());
        } else {
          addSnippets(summary, field, highlight);
        }
      }
      if (byName != null) {
        SimpleOrderedMap<Object> section = new SimpleOrderedMap<>();
        byName.forEach(section::add);
        summary.add(NamedHighlightParams.SECTION, section);
      }
      list.add(keys[doc], summary);
    }
    return list;
  }

  private static SortedMap<String, NamedList<Object>> addNamed(
      SortedMap<String, NamedList<Object>> byName, String field, Map<String, Object> highlights) {
    SortedMap<String, NamedList<Object>> into = byName == null ? new TreeMap<>() : byName;
    highlights.forEach(
        (name, highlight) ->
            addSnippets(
                into.computeIfAbsent(name, unused -> new SimpleOrderedMap<>()), field, highlight));
    return into;
  }

  private static void addSnippets(NamedList<Object> summary, String field, Object highlight) {
    if (highlight != null) {
      summary.add(field, highlight.toString().split(SNIPPET_SEPARATOR));
    }
  }

  private static final class NamedHighlighter extends SolrExtendedUnifiedHighlighter {

    private final LastMatches lastMatches = new LastMatches();

    NamedHighlighter(SolrQueryRequest req) {
      super(req);
    }

    Map<String, Object[]> highlight(String[] fields, Query query, int[] docIds, int[] maxPassages)
        throws IOException {
      return highlightFieldsAsObjects(
          fields, new MatchesRecordingQuery(query, lastMatches), docIds, maxPassages);
    }

    @Override
    protected Set<HighlightFlag> getFlags(String field) {
      Set<HighlightFlag> flags = super.getFlags(field);
      if (!flags.contains(HighlightFlag.WEIGHT_MATCHES)) {
        throw new SolrException(
            SolrException.ErrorCode.BAD_REQUEST,
            NamedHighlightParams.NAMED
                + " needs Lucene weight matches, but they are off for field '"
                + field
                + "' (check hl.weightMatches, hl.usePhraseHighlighter, hl.highlightMultiTerm)");
      }
      return flags;
    }

    @Override
    protected BreakIterator parseBreakIterator(String type, Locale locale) {
      return new MemoizingBreakIterator(super.parseBreakIterator(type, locale));
    }

    @Override
    protected FieldHighlighter newFieldHighlighter(
        String field,
        FieldOffsetStrategy fieldOffsetStrategy,
        BreakIterator breakIterator,
        PassageScorer passageScorer,
        int maxPassages,
        int maxNoHighlightPassages,
        PassageFormatter passageFormatter,
        Comparator<Passage> passageSortComparator) {
      return new NamedFieldHighlighter(
          field,
          fieldOffsetStrategy,
          breakIterator,
          CompactPassageScorer.of(passageScorer),
          maxPassages,
          maxNoHighlightPassages,
          passageFormatter,
          passageSortComparator,
          getFieldMatcher(field),
          lastMatches);
    }
  }
}
