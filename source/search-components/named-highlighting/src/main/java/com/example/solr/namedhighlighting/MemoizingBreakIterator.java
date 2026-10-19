package com.example.solr.namedhighlighting;

import java.text.BreakIterator;
import java.text.CharacterIterator;
import java.util.Arrays;

/**
 * Answers {@link #preceding} and {@link #following} from the pairs of consecutive boundaries it has
 * already found, and asks the base iterator only about text it has not seen. Highlighting a field
 * once per name looks up the same sentences over and over; a rule-based iterator rescans the text
 * on every call, this one does a binary search.
 *
 * <p>The boundaries are the base iterator's, and the answers follow the {@link BreakIterator}
 * contract exactly, including {@code following(end)} and {@code preceding(begin)}, which return
 * {@link #DONE} and leave the position unchanged; the JDK's rule-based iterators answer those, and
 * {@code preceding(end)}, according to where they were last positioned. The pairs live in two
 * parallel sorted arrays that are reused across {@link #setText} calls.
 */
final class MemoizingBreakIterator extends BreakIterator {

  private final BreakIterator base;
  private int[] starts = new int[16];
  private int[] ends = new int[16];
  private int size;
  private int current;
  private int begin;
  private int end;

  MemoizingBreakIterator(BreakIterator base) {
    this.base = base;
  }

  @Override
  public int first() {
    return moveTo(base.first());
  }

  @Override
  public int last() {
    return moveTo(base.last());
  }

  @Override
  public int next(int n) {
    int result = current;
    for (int i = 0; i < n && result != DONE; i++) {
      result = next();
    }
    for (int i = 0; i > n && result != DONE; i--) {
      result = previous();
    }
    return result;
  }

  @Override
  public int next() {
    return following(current);
  }

  @Override
  public int previous() {
    return preceding(current);
  }

  @Override
  public int following(int offset) {
    checkOffset(offset);
    if (offset == end) {
      return DONE;
    }
    int pair = pairAround(offset);
    return moveTo(ends[pair]);
  }

  @Override
  public int preceding(int offset) {
    checkOffset(offset);
    if (offset == begin) {
      return DONE;
    }
    int pair = pairAround(offset - 1);
    return moveTo(starts[pair]);
  }

  @Override
  public int current() {
    return current;
  }

  @Override
  public CharacterIterator getText() {
    return base.getText();
  }

  @Override
  public void setText(String newText) {
    base.setText(newText);
    reset();
  }

  @Override
  public void setText(CharacterIterator newText) {
    base.setText(newText);
    reset();
  }

  @Override
  public Object clone() {
    MemoizingBreakIterator clone = new MemoizingBreakIterator((BreakIterator) base.clone());
    clone.starts = starts.clone();
    clone.ends = ends.clone();
    clone.size = size;
    clone.current = current;
    clone.begin = begin;
    clone.end = end;
    return clone;
  }

  private int moveTo(int boundary) {
    current = boundary;
    return boundary;
  }

  private void reset() {
    CharacterIterator text = base.getText();
    begin = text.getBeginIndex();
    end = text.getEndIndex();
    size = 0;
    current = base.current();
  }

  private void checkOffset(int offset) {
    if (offset < begin || offset > end) {
      throw new IllegalArgumentException("offset out of bounds: " + offset);
    }
  }

  /**
   * Index of the consecutive boundaries {@code from <= offset < to}, learned from the base on a
   * miss. Only {@code following} below the end and {@code previous} are asked of the base: those do
   * not depend on where the base iterator happens to be positioned.
   */
  private int pairAround(int offset) {
    int at = Arrays.binarySearch(starts, 0, size, offset);
    at = at >= 0 ? at : -at - 2;
    if (at >= 0 && offset < ends[at]) {
      return at;
    }
    int after = base.following(offset);
    return insert(at + 1, base.previous(), after);
  }

  private int insert(int at, int from, int to) {
    if (size == starts.length) {
      starts = Arrays.copyOf(starts, size * 2);
      ends = Arrays.copyOf(ends, size * 2);
    }
    System.arraycopy(starts, at, starts, at + 1, size - at);
    System.arraycopy(ends, at, ends, at + 1, size - at);
    starts[at] = from;
    ends[at] = to;
    size++;
    return at;
  }
}
