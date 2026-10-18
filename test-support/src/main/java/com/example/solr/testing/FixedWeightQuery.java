package com.example.solr.testing;

import java.io.IOException;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Weight;

/** Hands out one fixed {@link Weight}, so tests can assert identity rather than equality. */
public final class FixedWeightQuery extends Query {

  private final Query delegate;
  private Weight weight;

  public FixedWeightQuery(Query delegate) {
    this.delegate = delegate;
  }

  public Weight weight(IndexSearcher searcher) throws IOException {
    if (weight == null) {
      weight = delegate.createWeight(searcher, ScoreMode.COMPLETE, 1f);
    }
    return weight;
  }

  @Override
  public Weight createWeight(IndexSearcher searcher, ScoreMode mode, float boost)
      throws IOException {
    return weight(searcher);
  }

  @Override
  public void visit(QueryVisitor visitor) {
    delegate.visit(visitor);
  }

  @Override
  public String toString(String field) {
    return "fixed(" + delegate.toString(field) + ")";
  }

  @Override
  public boolean equals(Object other) {
    return sameClassAs(other) && delegate.equals(((FixedWeightQuery) other).delegate);
  }

  @Override
  public int hashCode() {
    return classHash() * 31 + delegate.hashCode();
  }
}
