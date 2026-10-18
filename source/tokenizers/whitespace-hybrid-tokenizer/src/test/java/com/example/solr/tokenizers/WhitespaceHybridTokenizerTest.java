package com.example.solr.tokenizers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.core.WhitespaceTokenizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WhitespaceHybridTokenizerTest {

  private static Tokenizer tokenizer(int maxTokenLen, boolean softInterrupt) {
    return new WhitespaceHybridTokenizer(
        maxTokenLen, softInterrupt, Character::isWhitespace, cp -> !Character.isLetterOrDigit(cp));
  }

  private static Tokens tokenize(String text, int maxTokenLen, boolean softInterrupt) {
    return Tokens.of(tokenizer(maxTokenLen, softInterrupt), text);
  }

  @Provide
  Arbitrary<String> texts() {
    return Arbitraries.strings().withChars("abcXYZ019/.:-_ \t\n").withChars("😀é").ofMaxLength(200);
  }

  @Test
  void splitsOnWhitespaceWithOffsets() {
    assertThat(tokenize("  iron  man\tsuit\n", 255, true).tokens())
        .containsExactly(
            new Tokens.Token("iron", 2, 6),
            new Tokens.Token("man", 8, 11),
            new Tokens.Token("suit", 12, 16));
  }

  @Test
  void softInterruptCutsAtTheLastDelimiterAndKeepsItWithTheRemainder() {
    assertThat(tokenize("https://host.com/a/b/c/end next", 24, true).terms())
        .containsExactly("https://host.com/a/b/c", "/end", "next");
  }

  @Test
  void hardInterruptCutsExactlyAtTheLimit() {
    assertThat(tokenize("abcdefghij", 4, false).terms()).containsExactly("abcd", "efgh", "ij");
  }

  @Test
  void aRunWithoutDelimitersFallsBackToAHardCut() {
    assertThat(tokenize("abcdefghij", 4, true).terms()).containsExactly("abcd", "efgh", "ij");
  }

  @Test
  void aRunOfExactlyTheLimitIsKeptWhole() {
    assertThat(tokenize("abcd efgh", 4, true).terms()).containsExactly("abcd", "efgh");
  }

  @Test
  void finalOffsetIsTheInputLength() {
    assertThat(tokenize("iron man   ", 255, true).finalOffset()).isEqualTo(11);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 1024 * 1024 + 1})
  void rejectsMaxTokenLenOutsideTheSupportedRange(int maxTokenLen) {
    assertThatThrownBy(() -> tokenizer(maxTokenLen, true))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Property
  void noTokenExceedsTheLimit(
      @ForAll("texts") String text,
      @ForAll @IntRange(min = 1, max = 20) int max,
      @ForAll boolean soft) {
    assertThat(tokenize(text, max, soft).terms())
        .allSatisfy(term -> assertThat(term.codePointCount(0, term.length())).isBetween(1, max));
  }

  @Property
  void tokensConcatenateToTheInputWithoutWhitespace(
      @ForAll("texts") String text,
      @ForAll @IntRange(min = 1, max = 20) int max,
      @ForAll boolean soft) {
    assertThat(String.join("", tokenize(text, max, soft).terms()))
        .isEqualTo(text.replaceAll("\\s", ""));
  }

  @Property
  void offsetsPointAtTheTokenText(
      @ForAll("texts") String text,
      @ForAll @IntRange(min = 1, max = 20) int max,
      @ForAll boolean soft) {
    assertThat(tokenize(text, max, soft).tokens())
        .allSatisfy(
            token ->
                assertThat(text.substring(token.start(), token.end())).isEqualTo(token.term()));
  }

  @Property
  void withinTheLimitItBehavesExactlyLikeWhitespaceTokenizer(@ForAll("texts") String text) {
    assertThat(tokenize(text, 255, true)).isEqualTo(Tokens.of(new WhitespaceTokenizer(), text));
  }

  @Property
  void aReusedTokenizerGivesTheSameTokens(
      @ForAll("texts") String text, @ForAll @IntRange(min = 1, max = 20) int max) {
    Tokenizer reused = tokenizer(max, true);
    Tokens first = Tokens.of(reused, text);

    assertThat(Tokens.of(reused, text)).isEqualTo(first);
  }

  @Test
  void factoryReadsItsArguments() {
    Map<String, String> args =
        new HashMap<>(Map.of("rule", "unicode", "maxTokenLen", "4", "softInterrupt", "false"));

    Tokenizer tokenizer = new WhitespaceHybridTokenizerFactory(args).create();

    assertThat(Tokens.of(tokenizer, "abcdefg x").terms()).containsExactly("abcd", "efg", "x");
  }

  @Test
  void factoryRejectsUnknownArguments() {
    Map<String, String> args = new HashMap<>(Map.of("bogus", "1"));

    assertThatThrownBy(() -> new WhitespaceHybridTokenizerFactory(args))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("bogus");
  }

  @Test
  void factoryIsRegisteredUnderItsName() {
    assertThat(
            org.apache.lucene.analysis.TokenizerFactory.lookupClass(
                WhitespaceHybridTokenizerFactory.NAME))
        .isEqualTo(WhitespaceHybridTokenizerFactory.class);
  }
}
