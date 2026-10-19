package com.example.solr.namedhighlighting;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.BreakIterator;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.apache.lucene.search.uhighlight.LengthGoalBreakIterator;

/** Every answer, and the position it leaves, must be the base iterator's. */
class MemoizingBreakIteratorTest {

  enum Kind {
    SENTENCE,
    WORD,
    LINE,
    CHARACTER,
    MIN_LENGTH,
    CLOSEST_LENGTH;

    BreakIterator reference() {
      return goal(base());
    }

    /** The length-goal kinds wrap the memoizing iterator the way the highlighter does. */
    BreakIterator memoizing() {
      return goal(new MemoizingBreakIterator(base()));
    }

    private BreakIterator base() {
      return switch (this) {
        case WORD -> BreakIterator.getWordInstance(Locale.ROOT);
        case LINE -> BreakIterator.getLineInstance(Locale.ROOT);
        case CHARACTER -> BreakIterator.getCharacterInstance(Locale.ROOT);
        default -> BreakIterator.getSentenceInstance(Locale.ROOT);
      };
    }

    private BreakIterator goal(BreakIterator base) {
      return switch (this) {
        case MIN_LENGTH -> LengthGoalBreakIterator.createMinLength(base, 30, 0.33f);
        case CLOSEST_LENGTH -> LengthGoalBreakIterator.createClosestToLength(base, 30, 0.5f);
        default -> base;
      };
    }
  }

  record Op(int kind, double at) {
    int offset(int length) {
      return (int) Math.round(at * length);
    }

    int apply(BreakIterator iterator, int length) {
      int offset = offset(length);
      return switch (kind) {
        case 0, 1, 2 -> iterator.following(offset);
        case 3, 4, 5 -> iterator.preceding(offset);
        case 6 -> iterator.next();
        case 7 -> iterator.previous();
        case 8 -> iterator.first();
        default -> iterator.last();
      };
    }
  }

  @Provide
  Arbitrary<String> texts() {
    Arbitrary<String> word =
        Arbitraries.strings().withChars("abcdeXYZ").ofMinLength(1).ofMaxLength(9);
    Arbitrary<String> separator =
        Arbitraries.of(" ", " ", " ", ". ", "! ", "? ", "\n", ", ", "\u0000");
    return Combinators.combine(word, separator)
        .as(String::concat)
        .list()
        .ofMaxSize(60)
        .map(parts -> String.join("", parts));
  }

  @Provide
  Arbitrary<List<Op>> ops() {
    return Combinators.combine(
            Arbitraries.integers().between(0, 9), Arbitraries.doubles().between(0, 1))
        .as(Op::new)
        .list()
        .ofMaxSize(80);
  }

  /** The {@link BreakIterator} contract, evaluated over the base iterator's boundary set. */
  private static final class Oracle {
    private final int[] boundaries;
    private int current;

    Oracle(BreakIterator base, String text) {
      base.setText(text);
      this.boundaries =
          IntStream.iterate(base.first(), b -> b != BreakIterator.DONE, b -> base.next()).toArray();
    }

    int apply(Op op, int length) {
      int offset = op.offset(length);
      int result =
          switch (op.kind()) {
            case 0, 1, 2 -> after(offset);
            case 3, 4, 5 -> before(offset);
            case 6 -> after(current);
            case 7 -> before(current);
            case 8 -> boundaries[0];
            default -> boundaries[boundaries.length - 1];
          };
      if (result != BreakIterator.DONE) {
        current = result;
      }
      return result;
    }

    private int after(int offset) {
      return Arrays.stream(boundaries)
          .filter(b -> b > offset)
          .findFirst()
          .orElse(BreakIterator.DONE);
    }

    private int before(int offset) {
      return Arrays.stream(boundaries)
          .filter(b -> b < offset)
          .reduce((x, y) -> y)
          .orElse(BreakIterator.DONE);
    }
  }

  @Property(tries = 400)
  void followsTheBreakIteratorContract(
      @ForAll("baseKinds") Kind kind,
      @ForAll("texts") String first,
      @ForAll("texts") String second,
      @ForAll("ops") List<Op> ops) {
    BreakIterator memoizing = kind.memoizing();
    for (String text : List.of(first, second)) {
      Oracle oracle = new Oracle(kind.reference(), text);
      memoizing.setText(text);
      for (Op op : ops) {
        assertThat(op.apply(memoizing, text.length()))
            .as("%s", op)
            .isEqualTo(oracle.apply(op, text.length()));
        assertThat(memoizing.current()).as("current after %s", op).isEqualTo(oracle.current);
      }
    }
  }

  @Property(tries = 400)
  void lengthGoalsBreakAsOverTheBaseIterator(
      @ForAll("goalKinds") Kind kind,
      @ForAll("texts") String text,
      @ForAll("matches") List<int[]> matches) {
    BreakIterator reference = kind.reference();
    BreakIterator memoizing = kind.memoizing();
    reference.setText(text);
    memoizing.setText(text);
    for (int[] match : matches) {
      int start = Math.min(match[0], text.length());
      int end = Math.min(start + match[1], text.length());
      if (start >= end) {
        continue;
      }
      int center = start + (end - start) / 2;
      assertThat(memoizing.preceding(Math.max(start + 1, center)))
          .isEqualTo(reference.preceding(Math.max(start + 1, center)));
      assertThat(memoizing.following(Math.min(end - 1, center)))
          .isEqualTo(reference.following(Math.min(end - 1, center)));
    }
  }

  @Provide
  Arbitrary<Kind> baseKinds() {
    return Arbitraries.of(Kind.SENTENCE, Kind.WORD, Kind.LINE, Kind.CHARACTER);
  }

  @Provide
  Arbitrary<Kind> goalKinds() {
    return Arbitraries.of(Kind.MIN_LENGTH, Kind.CLOSEST_LENGTH);
  }

  @Provide
  Arbitrary<List<int[]>> matches() {
    return Combinators.combine(
            Arbitraries.integers().between(0, 600), Arbitraries.integers().between(1, 12))
        .as((start, length) -> new int[] {start, length})
        .list()
        .ofMaxSize(40);
  }

  @Property(tries = 100)
  void aCloneContinuesIndependently(@ForAll("texts") String text, @ForAll("ops") List<Op> ops) {
    BreakIterator original = Kind.SENTENCE.memoizing();
    original.setText(text);
    Oracle oracle = new Oracle(Kind.SENTENCE.reference(), text);
    ops.forEach(
        op -> {
          op.apply(original, text.length());
          oracle.apply(op, text.length());
        });
    BreakIterator clone = (BreakIterator) original.clone();
    original.setText("unrelated. text.");

    for (Op op : ops) {
      assertThat(op.apply(clone, text.length())).isEqualTo(oracle.apply(op, text.length()));
    }
  }
}
