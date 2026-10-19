package com.example.solr.weaknot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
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
    List<Word> words =
        WHITESPACE.splitAsStream(text.strip()).filter(w -> !w.isEmpty()).map(this::word).toList();
    List<Gapped> clauses = new ArrayList<>();
    int pendingGap = 0;
    for (Word word : words) {
      if (word.span().isPresent()) {
        int gap = clauses.isEmpty() ? 0 : pendingGap + word.leadingGap();
        clauses.add(new Gapped(gap, word.span().get()));
        pendingGap = word.trailingGap();
      } else if (!clauses.isEmpty()) {
        pendingGap += word.trailingGap();
      }
    }
    return clauses.isEmpty() ? Optional.empty() : Optional.of(near(clauses, slop));
  }

  private Word word(String word) {
    return isWildcard(word) ? new Word(Optional.of(wildcard(word)), 0, 0) : analyzed(word);
  }

  private static boolean isWildcard(String word) {
    return word.indexOf(WildcardQuery.WILDCARD_STRING) >= 0
        || word.indexOf(WildcardQuery.WILDCARD_CHAR) >= 0;
  }

  private SpanQuery wildcard(String word) {
    return new SpanMultiTermQueryWrapper<>(
        new WildcardQuery(new Term(field, wildcardNormalizer.apply(word))));
  }

  private Word analyzed(String word) {
    Analysis analysis = analyze(word);
    List<Gapped> positions = new ArrayList<>();
    for (Token token : analysis.tokens()) {
      SpanTermQuery term = new SpanTermQuery(new Term(field, token.term()));
      if (positions.isEmpty() || token.positionIncrement() > 0) {
        int gap = positions.isEmpty() ? 0 : token.positionIncrement() - 1;
        positions.add(new Gapped(gap, term));
      } else {
        positions.set(positions.size() - 1, positions.getLast().or(term));
      }
    }
    int leadingGap =
        analysis.tokens().isEmpty()
            ? 0
            : Math.max(0, analysis.tokens().getFirst().positionIncrement() - 1);
    return positions.isEmpty()
        ? new Word(Optional.empty(), 0, analysis.endIncrement())
        : new Word(Optional.of(near(positions, 0)), leadingGap, analysis.endIncrement());
  }

  private SpanQuery near(List<Gapped> clauses, int clauseSlop) {
    if (clauses.size() == 1) {
      return clauses.getFirst().span();
    }
    SpanNearQuery.Builder near = new SpanNearQuery.Builder(field, true).setSlop(clauseSlop);
    clauses.forEach(
        clause -> {
          if (clause.gap() > 0) {
            near.addGap(clause.gap());
          }
          near.addClause(clause.span());
        });
    return near.build();
  }

  private Analysis analyze(String word) {
    List<Token> tokens = new ArrayList<>();
    try (TokenStream stream = analyzer.tokenStream(field, word)) {
      CharTermAttribute term = stream.addAttribute(CharTermAttribute.class);
      PositionIncrementAttribute increment = stream.addAttribute(PositionIncrementAttribute.class);
      stream.reset();
      while (stream.incrementToken()) {
        tokens.add(new Token(term.toString(), increment.getPositionIncrement()));
      }
      stream.end();
      return new Analysis(tokens, increment.getPositionIncrement());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A word's span, with the positions removed by analysis before and after it. */
  private record Word(Optional<SpanQuery> span, int leadingGap, int trailingGap) {}

  private record Analysis(List<Token> tokens, int endIncrement) {}

  private record Gapped(int gap, SpanQuery span) {
    Gapped or(SpanQuery alternative) {
      SpanQuery[] alternatives =
          span instanceof SpanOrQuery any
              ? Stream.concat(Arrays.stream(any.getClauses()), Stream.of(alternative))
                  .toArray(SpanQuery[]::new)
              : new SpanQuery[] {span, alternative};
      return new Gapped(gap, new SpanOrQuery(alternatives));
    }
  }

  private record Token(String term, int positionIncrement) {}
}
