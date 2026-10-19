package com.example.solr.namedhighlighting;

import org.apache.lucene.search.NamedMatches;
import org.apache.lucene.search.Query;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.search.QParser;
import org.apache.solr.search.SyntaxError;

/**
 * Names the inner query with {@link NamedMatches#wrapQuery} when the request asks for named
 * highlights, and otherwise returns the inner query itself. The wrapper only adds a name to the
 * clause's {@code Matches}: scorers, counts and caching stay the inner weight's own. Returning the
 * bare query otherwise keeps every other consumer, including term-extracting highlighters that
 * cannot see through the wrapper, exactly as without {@code {!named}}.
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
    return inner == null || !NamedHighlightParams.requested(req.getParams())
        ? inner
        : NamedMatches.wrapQuery(name, inner);
  }
}
