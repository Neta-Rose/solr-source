package com.example.solr.namedhighlighting;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.FloatRange;
import net.jqwik.api.constraints.IntRange;
import org.apache.lucene.search.uhighlight.Passage;
import org.apache.lucene.search.uhighlight.PassageScorer;
import org.apache.lucene.util.BytesRef;
import org.junit.jupiter.api.Test;

/** The score must be Lucene's, bit for bit, or passages would rank differently. */
class CompactPassageScorerTest {

  @Provide
  Arbitrary<List<String>> terms() {
    return Arbitraries.of("a", "b", "c", "ab", "ba", "nike", "air max", "é", "")
        .list()
        .ofMaxSize(200);
  }

  @Property(tries = 1000)
  void scoresExactlyAsLucene(
      @ForAll("terms") List<String> terms,
      @ForAll @IntRange(min = 0, max = 5000) int start,
      @ForAll @IntRange(min = 1, max = 2000) int length,
      @ForAll @IntRange(min = 1, max = 100_000) int contentLength,
      @ForAll @FloatRange(min = 0.1f, max = 3f) float k1,
      @ForAll @FloatRange(min = 0f, max = 1f) float b,
      @ForAll @FloatRange(min = 1f, max = 200f) float pivot) {
    Passage passage = new Passage();
    passage.setStartOffset(start);
    passage.setEndOffset(start + length);
    for (int i = 0; i < terms.size(); i++) {
      passage.addMatch(start, start + 1, new BytesRef(terms.get(i)), 1 + i % 7);
    }
    PassageScorer lucene = new PassageScorer(k1, b, pivot);
    PassageScorer compact = CompactPassageScorer.of(lucene);

    int expected = Float.floatToRawIntBits(lucene.score(passage, contentLength));
    assertThat(Float.floatToRawIntBits(compact.score(passage, contentLength))).isEqualTo(expected);
    assertThat(Float.floatToRawIntBits(compact.score(passage, contentLength))).isEqualTo(expected);
  }

  @Test
  void leavesAScorerThatMayOverrideScoreAlone() {
    PassageScorer custom = new PassageScorer() {};

    assertThat(CompactPassageScorer.of(custom)).isSameAs(custom);
  }
}
