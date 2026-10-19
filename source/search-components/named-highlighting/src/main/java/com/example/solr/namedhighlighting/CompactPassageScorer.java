package com.example.solr.namedhighlighting;

import java.util.Arrays;
import org.apache.lucene.search.uhighlight.Passage;
import org.apache.lucene.search.uhighlight.PassageScorer;
import org.apache.lucene.util.BytesRef;

/**
 * Scores exactly as {@link PassageScorer#score} does, without its per-passage {@code BytesRefHash}
 * and two arrays: a 32 KB block for every candidate passage, often the largest allocation of a
 * highlight request. Distinct terms are found with an open-addressing table of match indices whose
 * scratch arrays are reused, so the terms are summed in the same first-occurrence order and the
 * float result is identical. Single-threaded, like the field highlighter that owns it.
 */
final class CompactPassageScorer extends PassageScorer {

  private final PassageScorer formula;
  private int[] slots = new int[64];
  private int[] passageFreqs = new int[64];

  private CompactPassageScorer(PassageScorer formula) {
    this.formula = formula;
  }

  /** Wraps a stock scorer. A subclass, which may override the formula, is returned unchanged. */
  static PassageScorer of(PassageScorer scorer) {
    return scorer.getClass() == PassageScorer.class ? new CompactPassageScorer(scorer) : scorer;
  }

  @Override
  public float weight(int contentLength, int totalTermFreq) {
    return formula.weight(contentLength, totalTermFreq);
  }

  @Override
  public float tf(int freq, int passageLen) {
    return formula.tf(freq, passageLen);
  }

  @Override
  public float norm(int passageStart) {
    return formula.norm(passageStart);
  }

  @Override
  public float score(Passage passage, int contentLength) {
    int matches = passage.getNumMatches();
    countDistinctTerms(passage.getMatchTerms(), matches);
    int[] freqsInDoc = passage.getMatchTermFreqsInDoc();
    double score = 0d;
    for (int i = 0; i < matches; i++) {
      if (passageFreqs[i] > 0) {
        score += tf(passageFreqs[i], passage.getLength()) * weight(contentLength, freqsInDoc[i]);
      }
    }
    return (float) (score * norm(passage.getStartOffset()));
  }

  /**
   * Leaves in {@code passageFreqs[i]} the passage frequency of term {@code i} when {@code i} is its
   * first occurrence, and zero otherwise.
   */
  private void countDistinctTerms(BytesRef[] terms, int matches) {
    int tableSize = Integer.highestOneBit(Math.max(matches, 4)) << 2;
    if (slots.length < tableSize) {
      slots = new int[tableSize];
    }
    if (passageFreqs.length < matches) {
      passageFreqs = new int[tableSize];
    }
    Arrays.fill(slots, 0, tableSize, -1);
    Arrays.fill(passageFreqs, 0, matches, 0);
    int mask = tableSize - 1;
    for (int i = 0; i < matches; i++) {
      int slot = terms[i].hashCode() & mask;
      while (slots[slot] >= 0 && !terms[slots[slot]].bytesEquals(terms[i])) {
        slot = (slot + 1) & mask;
      }
      if (slots[slot] < 0) {
        slots[slot] = i;
      }
      passageFreqs[slots[slot]]++;
    }
  }
}
