package com.example.solr.namedhighlighting;

import org.apache.lucene.search.NamedMatches;
import org.apache.lucene.search.Query;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.SyntaxError;

/**
 * Returns the inner query itself, so that searching, caching and every other consumer see exactly
 * the unnamed query. Only for named highlighting is the name kept: in {@link
 * NamedHighlightMode#SNIPPETS} mode by {@link NamedMatches#wrapQuery}, which only adds the name to
 * the clause's {@code Matches}, and in {@link NamedHighlightMode#NAMES} mode in the request's
 * {@link NamedClauses}.
 */
final class NamedQParser extends QParser {

  static final String NAME = "name";
  static final String DEF_TYPE = "defType";

  NamedQParser(String qstr, SolrParams localParams, SolrParams params, SolrQueryRequest req) {
    super(qstr, localParams, params, req);
  }

  @Override
  public Query parse() throws SyntaxError {
    SolrParams local = localParams == null ? SolrParams.of() : localParams;
    String name = local.get(NAME);
    if (name == null || name.isBlank()) {
      throw new SyntaxError("{!named} requires a non-blank 'name' local param");
    }
    if (qstr == null || qstr.isBlank()) {
      throw new SyntaxError("{!named name=" + name + "} has no query (use v=... or trailing text)");
    }
    Query inner = subQuery(qstr, local.get(DEF_TYPE, "lucene")).getQuery();
    if (inner == null || !NamedHighlightParams.requested(req.getParams())) {
      return inner;
    }
    return switch (NamedHighlightMode.of(req.getParams())) {
      case SNIPPETS -> NamedMatches.wrapQuery(name, inner);
      case NAMES -> {
        NamedClauses.of(req).add(name, inner);
        yield inner;
      }
    };
  }
}
