package com.example.solr.clausestats;

import java.util.Locale;
import java.util.Optional;
import org.apache.solr.common.SolrException;

/** What a tapped clause accumulates: a document count, or the count plus score aggregates. */
public enum CollectMode {
  COUNT,
  SCORE;

  public String wireName() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static CollectMode parse(String value) {
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "count" -> COUNT;
      case "score" -> SCORE;
      default ->
          throw new SolrException(
              SolrException.ErrorCode.BAD_REQUEST,
              "collect must be 'count' or 'score', got: " + value);
    };
  }

  public static Optional<CollectMode> parseOptional(String value) {
    return Optional.ofNullable(value).filter(v -> !v.isBlank()).map(CollectMode::parse);
  }

  CollectMode and(CollectMode other) {
    return this == SCORE && other == SCORE ? SCORE : COUNT;
  }
}
