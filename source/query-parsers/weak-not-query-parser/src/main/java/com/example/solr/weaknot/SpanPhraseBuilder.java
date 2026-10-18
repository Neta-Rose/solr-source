package com.example.solr.weaknot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.queries.spans.SpanMultiTermQueryWrapper;
import org.apache.lucene.queries.spans.SpanNearQuery;
import org.apache.lucene.queries.spans.SpanOrQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import org.apache.lucene.queries.spans.SpanTermQuery;
import org.apache.lucene.search.WildcardQuery;
import org.apache.lucene.util.BytesRef;
import org.apache.solr.schema.FieldType;
import org.apache.solr.schema.TextField;

/**
 * Turns whitespace-separated text into an ordered span phrase. Literal words go through the field's
 * query analyzer; words containing {@code *} or {@code ?} skip tokenization and become wildcard
 * spans normalized like Solr's own wildcard terms.
 */
final class SpanPhraseBuilder {

  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private final String field;
  private final Analyzer analyzer;
  private final Function<String, BytesRef> wildcardNormalizer;
  private final int slop;

  SpanPhraseBuilder(
      String field, Analyzer analyzer, Function<String, BytesRef> wildcardNormalizer, int slop) {
    this.field = field;
    this.analyzer = analyzer;
    this.wildcardNormalizer = wildcardNormalizer;
    this.slop = slop;
  }

  static SpanPhraseBuilder forField(String field, FieldType type, int slop) {
    Analyzer analyzer = type.getQueryAnalyzer();
    Function<String, BytesRef> normalizer =
        type instanceof TextField text
            ? word -> TextField.analyzeMultiTerm(field, word, text.getMultiTermAnalyzer())
            : word -> analyzer.normalize(field, word);
    return new SpanPhraseBuilder(field, analyzer, normalizer, slop);
  }

  Optional<SpanQuery> build(String text) {
    List<SpanQuery> words =
        WHITESPACE
            .splitAsStream(text.strip())
            .filter(word -> !word.isEmpty())
            .map(this::word)
            .flatMap(Optional::stream)
            .toList();
    return words.isEmpty() ? Optional.empty() : Optional.of(ordered(words, slop));
  }

  private Optional<SpanQuery> word(String word) {
    return isWildcard(word) ? Optional.of(wildcard(word)) : analyzed(word);
  }

  private static boolean isWildcard(String word) {
    return word.indexOf(WildcardQuery.WILDCARD_STRING) >= 0
        || word.indexOf(WildcardQuery.WILDCARD_CHAR) >= 0;
  }

  private SpanQuery wildcard(String word) {
    return new SpanMultiTermQueryWrapper<>(
        new WildcardQuery(new Term(field, wildcardNormalizer.apply(word))));
  }

  private Optional<SpanQuery> analyzed(String word) {
    List<Position> positions = positions(tokens(word));
    if (positions.isEmpty()) {
      return Optional.empty();
    }
    if (positions.size() == 1) {
      return Optional.of(positions.getFirst().query());
    }
    SpanNearQuery.Builder near = new SpanNearQuery.Builder(field, true).setSlop(0);
    positions.forEach(
        position -> {
          if (position.gap() > 0) {
            near.addGap(position.gap());
          }
          near.addClause(position.query());
        });
    return Optional.of(near.build());
  }

  private SpanQuery ordered(List<SpanQuery> clauses, int clauseSlop) {
    if (clauses.size() == 1) {
      return clauses.getFirst();
    }
    SpanNearQuery.Builder near = new SpanNearQuery.Builder(field, true).setSlop(clauseSlop);
    clauses.forEach(near::addClause);
    return near.build();
  }

  private List<Position> positions(List<Token> tokens) {
    List<Position> positions = new ArrayList<>();
    for (Token token : tokens) {
      SpanTermQuery term = new SpanTermQuery(new Term(field, token.term()));
      if (positions.isEmpty() || token.positionIncrement() > 0) {
        int gap = positions.isEmpty() ? 0 : token.positionIncrement() - 1;
        positions.add(new Position(gap, new ArrayList<>(List.of(term))));
      } else {
        positions.getLast().alternatives().add(term);
      }
    }
    return positions;
  }

  private List<Token> tokens(String word) {
    List<Token> tokens = new ArrayList<>();
    try (TokenStream stream = analyzer.tokenStream(field, word)) {
      CharTermAttribute term = stream.addAttribute(CharTermAttribute.class);
      PositionIncrementAttribute increment = stream.addAttribute(PositionIncrementAttribute.class);
      stream.reset();
      while (stream.incrementToken()) {
        tokens.add(new Token(term.toString(), increment.getPositionIncrement()));
      }
      stream.end();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return tokens;
  }

  private record Token(String term, int positionIncrement) {}

  private record Position(int gap, List<SpanQuery> alternatives) {
    SpanQuery query() {
      return alternatives.size() == 1
          ? alternatives.getFirst()
          : new SpanOrQuery(alternatives.toArray(SpanQuery[]::new));
    }
  }
}
