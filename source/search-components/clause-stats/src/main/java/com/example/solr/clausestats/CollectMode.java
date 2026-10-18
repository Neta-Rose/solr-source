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

import org.apache.solr.common.SolrException;

/** What a tapped clause accumulates. Selected once, at supplier-construction time. */
public enum CollectMode {
  /** Document count only. */
  COUNT,
  /** Document count plus score sum, sum of squares, and max. */
  SCORE;

  /** Wire and request-parameter spelling; also the value of the {@code collected} response field. */
  public String wireName() {
    return name().toLowerCase(java.util.Locale.ROOT);
  }

  /**
   * Parses a per-clause {@code collect} override. Returns null for a null or blank value, meaning
   * "no override, inherit the request default" -- distinct from a malformed value, which is a 400.
   */
  public static CollectMode parseOrNull(String v) {
    if (v == null || v.isBlank()) {
      return null;
    }
    return parse(v);
  }

  /** Parses a required {@code collect} value, throwing {@link SolrException} on anything else. */
  public static CollectMode parse(String v) {
    switch (v.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "count":
        return COUNT;
      case "score":
        return SCORE;
      default:
        throw new SolrException(
            SolrException.ErrorCode.BAD_REQUEST,
            "collect must be 'count' or 'score', got: " + v);
    }
  }
}
