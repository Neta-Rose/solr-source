package com.example.solr.weaknot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Optional;
import org.apache.lucene.queries.spans.SpanNotQuery;
import org.apache.lucene.queries.spans.SpanOrQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.schema.FieldType;
import org.apache.solr.search.QParser;
import org.apache.solr.search.SyntaxError;

final class WeakNotQParser extends QParser {

  WeakNotQParser(String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    super(qstr, localParams, params, req);
  }

  @Override
  public Query parse() throws SyntaxError {
    WeakNotParams weakNot = WeakNotParams.parse(qstr, localParams, params);
    FieldType fieldType = req.getSchema().getFieldTypeNoEx(weakNot.field());
    if (fieldType == null) {
      throw new SyntaxError("weakNot: unknown field '" + weakNot.field() + "'");
    }
    SpanPhraseBuilder phrases =
        SpanPhraseBuilder.forField(weakNot.field(), fieldType, weakNot.slop());
    try {
      Query query =
          phrases
              .build(weakNot.include())
              .map(include -> excluding(include, exclusions(phrases, weakNot), weakNot))
              .orElseGet(() -> new MatchNoDocsQuery("weakNot: query text analyzed to no terms"));
      return req.getSearcher().rewrite(query);
    } catch (UncheckedIOException e) {
      throw new SyntaxError("weakNot: failed to analyze query text", e);
    } catch (IndexSearcher.TooManyClauses e) {
      throw new SyntaxError(
          "weakNot: wildcards expand to more than "
              + IndexSearcher.getMaxClauseCount()
              + " terms; use a more specific pattern",
          e);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Optional<SpanQuery> exclusions(SpanPhraseBuilder phrases, WeakNotParams weakNot) {
    List<SpanQuery> excludes =
        weakNot.excludes().stream().map(phrases::build).flatMap(Optional::stream).toList();
    return switch (excludes.size()) {
      case 0 -> Optional.empty();
      case 1 -> Optional.of(excludes.getFirst());
      default -> Optional.of(new SpanOrQuery(excludes.toArray(SpanQuery[]::new)));
    };
  }

  private static Query excluding(
      SpanQuery include, Optional<SpanQuery> exclude, WeakNotParams weakNot) {
    // SpanNotQuery measures pre/post from the include span, the mirror image of before/after.
    return exclude
        .<Query>map(e -> new SpanNotQuery(include, e, weakNot.after(), weakNot.before()))
        .orElse(include);
  }
}
