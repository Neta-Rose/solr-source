package com.example.solr.weaknot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.apache.lucene.queries.spans.SpanMultiTermQueryWrapper;
import org.apache.lucene.queries.spans.SpanNearQuery;
import org.apache.lucene.queries.spans.SpanOrQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import org.apache.lucene.queries.spans.SpanTermQuery;
import org.apache.lucene.search.WildcardQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SpanPhraseBuilderTest {

  private static final String FIELD = "content";

  private static SpanPhraseBuilder standard(int slop) {
    Analyzer analyzer = new StandardAnalyzer();
    return new SpanPhraseBuilder(FIELD, analyzer, word -> analyzer.normalize(FIELD, word), slop);
  }

  private static SpanPhraseBuilder withStopwords() {
    Analyzer analyzer = new StandardAnalyzer(EnglishAnalyzer.ENGLISH_STOP_WORDS_SET);
    return new SpanPhraseBuilder(FIELD, analyzer, word -> analyzer.normalize(FIELD, word), 0);
  }

  private static SpanPhraseBuilder canned(Token... tokens) {
    Analyzer analyzer =
        new Analyzer() {
          @Override
          protected TokenStreamComponents createComponents(String fieldName) {
            return new TokenStreamComponents(new CannedTokenizer(List.of(tokens)));
          }
        };
    return new SpanPhraseBuilder(FIELD, analyzer, word -> analyzer.normalize(FIELD, word), 0);
  }

  @Test
  void singleWordBecomesSpanTerm() {
    assertThat(standard(0).build("Iron"))
        .get()
        .isInstanceOfSatisfying(
            SpanTermQuery.class, term -> assertThat(term.getTerm().text()).isEqualTo("iron"));
  }

  @Test
  void phraseBecomesOrderedSpanNearWithTheRequestedSlop() {
    assertThat(standard(2).build("iron man"))
        .get()
        .isInstanceOfSatisfying(
            SpanNearQuery.class,
            near -> {
              assertThat(near.isInOrder()).isTrue();
              assertThat(near.getSlop()).isEqualTo(2);
              assertThat(near.getClauses())
                  .extracting(clause -> ((SpanTermQuery) clause).getTerm().text())
                  .containsExactly("iron", "man");
            });
  }

  @Test
  void wildcardWordSkipsTokenizationButIsNormalized() {
    assertThat(standard(0).build("M?N"))
        .get()
        .isInstanceOfSatisfying(
            SpanMultiTermQueryWrapper.class,
            wrapper ->
                assertThat(((WildcardQuery) wrapper.getWrappedQuery()).getTerm().text())
                    .isEqualTo("m?n"));
  }

  @Test
  void literalAndWildcardWordsMixInOnePhrase() {
    assertThat(standard(0).build("iron m*"))
        .get()
        .isInstanceOfSatisfying(
            SpanNearQuery.class,
            near ->
                assertThat(near.getClauses())
                    .hasExactlyElementsOfTypes(
                        SpanTermQuery.class, SpanMultiTermQueryWrapper.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", "\t\n"})
  void blankTextBuildsNothing(String text) {
    assertThat(standard(0).build(text)).isEmpty();
  }

  @Test
  void tokensSharingAPositionCollapseIntoSpanOr() {
    SpanQuery span =
        canned(new Token("iron", 1), new Token("ferrous", 0)).build("iron").orElseThrow();

    assertThat(span)
        .isInstanceOfSatisfying(
            SpanOrQuery.class,
            or ->
                assertThat(or.getClauses())
                    .extracting(clause -> ((SpanTermQuery) clause).getTerm().text())
                    .containsExactly("iron", "ferrous"));
  }

  @Test
  void positionGapWithinAWordBecomesAGapClause() {
    SpanQuery span =
        canned(new Token("iron", 1), new Token("clad", 3)).build("ironclad").orElseThrow();

    assertThat(span)
        .isInstanceOfSatisfying(
            SpanNearQuery.class,
            near -> {
              assertThat(near.getClauses()).hasSize(3);
              assertThat(near.getClauses()[1].getClass().getSimpleName()).isEqualTo("SpanGapQuery");
            });
  }

  private record Token(String term, int positionIncrement) {}

  private static final class CannedTokenizer extends Tokenizer {
    private final List<Token> tokens;
    private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
    private final PositionIncrementAttribute increment =
        addAttribute(PositionIncrementAttribute.class);
    private int next;

    CannedTokenizer(List<Token> tokens) {
      this.tokens = tokens;
    }

    @Override
    public boolean incrementToken() {
      if (next == tokens.size()) {
        return false;
      }
      clearAttributes();
      Token token = tokens.get(next++);
      term.append(token.term());
      increment.setPositionIncrement(token.positionIncrement());
      return true;
    }

    @Override
    public void reset() throws IOException {
      super.reset();
      next = 0;
    }
  }

  @ParameterizedTest
  @CsvSource({
    "man of steel, 'spanNear([content:man, SpanGap(:1), content:steel], 0, true)'",
    "man of the steel, 'spanNear([content:man, SpanGap(:2), content:steel], 0, true)'",
    "the iron, content:iron",
    "iron the, content:iron",
    "iron - man, 'spanNear([content:iron, content:man], 0, true)'"
  })
  void removedWordsLeaveGapsButPunctuationDoesNot(String text, String expected) {
    assertThat(withStopwords().build(text)).get().hasToString(expected);
  }

  @Test
  void textOfOnlyStopwordsBuildsNothing() {
    assertThat(withStopwords().build("of the")).isEmpty();
  }
}
