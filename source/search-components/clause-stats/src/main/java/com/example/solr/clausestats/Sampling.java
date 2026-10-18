package com.example.solr.clausestats;

/**
 * Deterministic document sampling: membership is a pure function of the global document id, so
 * every clause in a request samples exactly the same documents and their shares stay comparable.
 */
final class Sampling {

  static final int SCALE = 10_000;

  private Sampling() {}

  /** MurmurHash3's fmix32 finalizer over a golden-ratio premix, bucketed out of {@link #SCALE}. */
  static boolean selects(int globalDoc, int threshold) {
    int h = globalDoc * 0x9E3779B1;
    h ^= h >>> 16;
    h *= 0x85EBCA6B;
    h ^= h >>> 13;
    h *= 0xC2B2AE35;
    h ^= h >>> 16;
    return Math.floorMod(h, SCALE) < threshold;
  }

  static int thresholdFor(float rate) {
    return Math.round(rate * SCALE);
  }
}
