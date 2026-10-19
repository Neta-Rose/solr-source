package com.example.solr.tokenizers;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.charfilter.MappingCharFilter;
import org.apache.lucene.analysis.charfilter.NormalizeCharMap;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.tests.analysis.ValidatingTokenFilter;

/**
 * Lucene's token stream contract holds for any input, including behind an offset-shifting char
 * filter.
 */
class TokenStreamContractTest {

  private static final NormalizeCharMap MAPPING = mapping();

  private static NormalizeCharMap mapping() {
    NormalizeCharMap.Builder builder = new NormalizeCharMap.Builder();
    builder.add("ph", "f");
    builder.add("&amp;", "&");
    builder.add("x", "ks");
    builder.add("--", " ");
    return builder.build();
  }

  @Provide
  Arbitrary<String> texts() {
    return Arbitraries.strings()
        .withChars("abphx&amp;-/.: \t\n019")
        .withChars("😀é ")
        .ofMaxLength(300);
  }

  private static Analyzer analyzer(int maxTokenLen, boolean softInterrupt, boolean charFilter) {
    return new Analyzer() {
      @Override
      protected TokenStreamComponents createComponents(String field) {
        Tokenizer tokenizer =
            new WhitespaceHybridTokenizer(
                maxTokenLen,
                softInterrupt,
                Character::isWhitespace,
                cp -> !Character.isLetterOrDigit(cp));
        return new TokenStreamComponents(
            tokenizer, new ValidatingTokenFilter(tokenizer, "whitespaceHybrid"));
      }

      @Override
      protected Reader initReader(String field, Reader reader) {
        return charFilter ? new MappingCharFilter(MAPPING, reader) : reader;
      }
    };
  }

  private static List<int[]> offsets(Analyzer analyzer, String text) throws IOException {
    List<int[]> offsets = new ArrayList<>();
    try (TokenStream stream = analyzer.tokenStream("f", new StringReader(text))) {
      OffsetAttribute offset = stream.addAttribute(OffsetAttribute.class);
      stream.reset();
      while (stream.incrementToken()) {
        offsets.add(new int[] {offset.startOffset(), offset.endOffset()});
      }
      stream.end();
      offsets.add(new int[] {offset.endOffset(), offset.endOffset()});
    }
    return offsets;
  }

  @Property(tries = 500)
  void streamsAreValidAndOffsetsStayInsideTheOriginalText(
      @ForAll("texts") String text,
      @ForAll @IntRange(min = 1, max = 16) int maxTokenLen,
      @ForAll boolean softInterrupt,
      @ForAll boolean charFilter)
      throws IOException {
    try (Analyzer analyzer = analyzer(maxTokenLen, softInterrupt, charFilter)) {
      List<int[]> offsets = offsets(analyzer, text);
      int[] end = offsets.removeLast();

      assertThat(end[0]).isEqualTo(text.length());
      assertThat(offsets)
          .allSatisfy(o -> assertThat(o[0]).isBetween(0, o[1]))
          .allSatisfy(o -> assertThat(o[1]).isLessThanOrEqualTo(text.length()));
      for (int i = 1; i < offsets.size(); i++) {
        assertThat(offsets.get(i)[0]).isGreaterThanOrEqualTo(offsets.get(i - 1)[0]);
      }
    }
  }

  @Property(tries = 200)
  void reusingAnAnalyzerAcrossInputsIsStateless(
      @ForAll("texts") String first, @ForAll("texts") String second) throws IOException {
    try (Analyzer reused = analyzer(8, true, true);
        Analyzer fresh = analyzer(8, true, true)) {
      offsets(reused, first);
      assertThat(offsets(reused, second)).containsExactlyElementsOf(offsets(fresh, second));
    }
  }
}
