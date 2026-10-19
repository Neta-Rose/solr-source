package com.example.solr.namedhighlighting;

import java.io.IOException;
import java.util.Objects;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.FilterWeight;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Matches;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Weight;

/**
 * Hands the root {@link Matches} of each {@link Weight#matches} call to a {@link LastMatches}. The
 * unified highlighter flattens the matches tree into offsets and drops it; recording the root keeps
 * the {@code NamedMatches} nodes within reach without re-running the query. Highlighter-internal:
 * it is never cached, and it is transparent to term extraction and rewriting.
 */
final class MatchesRecordingQuery extends Query {

  private final Query in;
  private final LastMatches sink;

  MatchesRecordingQuery(Query in, LastMatches sink) {
    this.in = Objects.requireNonNull(in);
    this.sink = Objects.requireNonNull(sink);
  }

  @Override
  public Weight createWeight(IndexSearcher searcher, ScoreMode scoreMode, float boost)
      throws IOException {
    return new FilterWeight(this, in.createWeight(searcher, scoreMode, boost)) {
      @Override
      public Matches matches(LeafReaderContext context, int doc) throws IOException {
        Matches matches = in.matches(context, doc);
        sink.record(matches);
        return matches;
      }
    };
  }

  @Override
  @SuppressWarnings("ReferenceEquality")
  public Query rewrite(IndexSearcher searcher) throws IOException {
    Query rewritten = in.rewrite(searcher);
    return rewritten == in ? this : new MatchesRecordingQuery(rewritten, sink);
  }

  @Override
  public void visit(QueryVisitor visitor) {
    in.visit(visitor);
  }

  @Override
  public String toString(String field) {
    return in.toString(field);
  }

  @Override
  @SuppressWarnings("ReferenceEquality")
  public boolean equals(Object other) {
    return sameClassAs(other)
        && sink == ((MatchesRecordingQuery) other).sink
        && in.equals(((MatchesRecordingQuery) other).in);
  }

  @Override
  public int hashCode() {
    return 31 * classHash() + in.hashCode();
  }
}
