package com.example.solr.tokenfilters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.apache.lucene.analysis.TokenFilterFactory;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.core.KeywordTokenizer;
import org.apache.lucene.analysis.core.WhitespaceTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.junit.jupiter.api.Test;

class UppercaseMockFilterTest {

  private static List<String> filter(String text, org.apache.lucene.analysis.Tokenizer tokenizer)
      throws IOException {
    tokenizer.setReader(new StringReader(text));
    List<String> terms = new ArrayList<>();
    try (TokenStream stream = new UppercaseMockFilterFactory(new HashMap<>()).create(tokenizer)) {
      CharTermAttribute term = stream.addAttribute(CharTermAttribute.class);
      stream.reset();
      while (stream.incrementToken()) {
        terms.add(term.toString());
      }
      stream.end();
    }
    return terms;
  }

  @Test
  void upperCasesEveryToken() throws IOException {
    assertThat(filter("iron Man ßuit", new WhitespaceTokenizer()))
        .containsExactly("IRON", "MAN", "ßUIT");
  }

  @Property
  void matchesCodePointWiseUpperCasing(@ForAll String text) throws IOException {
    String expected =
        text.codePoints()
            .map(Character::toUpperCase)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();

    assertThat(filter(text, new KeywordTokenizer())).containsExactly(expected);
  }

  @Test
  void isRegisteredUnderItsName() {
    assertThat(TokenFilterFactory.lookupClass(UppercaseMockFilterFactory.NAME))
        .isEqualTo(UppercaseMockFilterFactory.class);
  }

  @Test
  void rejectsUnknownArguments() {
    Map<String, String> args = new HashMap<>(Map.of("bogus", "1"));

    assertThatThrownBy(() -> new UppercaseMockFilterFactory(args))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
