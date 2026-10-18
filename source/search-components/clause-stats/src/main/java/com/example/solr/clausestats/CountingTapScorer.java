/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.example.solr.clausestats;

import org.apache.lucene.search.Scorer;

import java.io.IOException;

/**
 * Taps {@code score()} for the document count only. Selected when the effective collect mode is
 * {@code count}.
 *
 * Still taps {@code score()} rather than {@code iterator()}, deliberately: the question is "how many
 * documents in the result set did this clause contribute to", and only the scoring pass answers it.
 * See the note in {@link TapQuery#createWeight}.
 */
final class CountingTapScorer extends TapScorerBase {

  CountingTapScorer(Scorer in, LeafAccum accum, int docBase, int sampleThreshold, boolean exact) {
    super(in, accum, docBase, sampleThreshold, exact);
  }

  @Override
  public float score() throws IOException {
    float s = in.score();
    int d = in.docID();
    if (d != accum.lastDoc) {
      accum.lastDoc = d;
      if (sampleThreshold == Sampling.SCALE || Sampling.selects(docBase + d, sampleThreshold)) {
        accum.n++;
      }
    }
    return s;
  }
}
