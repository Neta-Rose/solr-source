package com.example.solr.namedhighlighting;

import org.apache.lucene.search.Matches;

/**
 * The {@link Matches} most recently computed through a {@link MatchesRecordingQuery}. Confined to
 * the thread of the highlighter that owns it, which computes one document and field at a time.
 */
final class LastMatches {

  private Matches matches;

  void record(Matches matches) {
    this.matches = matches;
  }

  void clear() {
    matches = null;
  }

  /** Returns and clears the recorded matches; {@code null} when none were computed. */
  Matches take() {
    Matches taken = matches;
    matches = null;
    return taken;
  }
}
