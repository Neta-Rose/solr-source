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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Tag validation, and matching of the {@code clauseStats.tags} pattern list against a dotted tag.
 *
 * Pure: no Solr request types in the signatures, so the whole matching table is unit testable
 * without a running core.
 *
 * Pattern forms, matched against the full dotted tag:
 *   exact       "recency"      matches only "recency"
 *   prefix      "content.*"    matches "content.phrase", but NOT bare "content"
 *   subtree     "content.**"   matches "content" AND everything beneath it
 *   all         "*"            matches everything (the default)
 *
 * The {@code .*} / {@code .**} distinction is the subtle one and is deliberate: {@code content.*}
 * selects the children of a group without the group's own aggregate clause, {@code content.**}
 * selects the group and its children together.
 */
public final class TagSelector {

  /** Selects every tag; the default when {@code clauseStats.tags} is absent. */
  public static final TagSelector ALL = new TagSelector(List.of(new Pat(Kind.ALL, "*")));

  private static final Pattern VALID_TAG = Pattern.compile("[A-Za-z0-9_.\\-]{1,128}");

  private enum Kind {
    ALL,
    EXACT,
    PREFIX,
    SUBTREE
  }

  private record Pat(Kind kind, String value) {}

  private final List<Pat> patterns;

  private TagSelector(List<Pat> patterns) {
    this.patterns = patterns;
  }

  /**
   * Validates a {@code tag} local param.
   *
   * A missing or malformed tag is a 400. There is deliberately no fallback default tag: a typo that
   * silently produced no stats, or worse merged two clauses under one label, is far worse than a
   * rejected request.
   */
  public static String validate(String tag) {
    if (tag == null || tag.isEmpty()) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST, "{!tap} requires a 'tag' local param");
    }
    if (!VALID_TAG.matcher(tag).matches()) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST,
          "{!tap} tag must match [A-Za-z0-9_.-]{1,128}, got: " + tag);
    }
    return tag;
  }

  /** Parses a csv of patterns. A null or blank list means {@link #ALL}. */
  public static TagSelector parse(String csv) {
    if (csv == null || csv.isBlank()) {
      return ALL;
    }
    List<Pat> parsed = new ArrayList<>();
    for (String raw : csv.split(",")) {
      String p = raw.trim();
      if (p.isEmpty()) {
        continue;
      }
      if (p.equals("*")) {
        return ALL;
      } else if (p.endsWith(".**")) {
        parsed.add(new Pat(Kind.SUBTREE, p.substring(0, p.length() - 3)));
      } else if (p.endsWith(".*")) {
        parsed.add(new Pat(Kind.PREFIX, p.substring(0, p.length() - 2)));
      } else {
        parsed.add(new Pat(Kind.EXACT, validate(p)));
      }
    }
    return parsed.isEmpty() ? ALL : new TagSelector(List.copyOf(parsed));
  }

  /** Whether the tag is instrumented. Evaluated once per clause per request, never per document. */
  public boolean selects(String tag) {
    for (Pat p : patterns) {
      switch (p.kind()) {
        case ALL:
          return true;
        case EXACT:
          if (tag.equals(p.value())) {
            return true;
          }
          break;
        case PREFIX:
          // "content.*" -> the child must be strictly below "content.", so bare "content" misses.
          if (tag.length() > p.value().length() + 1
              && tag.startsWith(p.value())
              && tag.charAt(p.value().length()) == '.') {
            return true;
          }
          break;
        case SUBTREE:
          // "content.**" -> the node itself, or anything below it.
          if (tag.equals(p.value())
              || (tag.length() > p.value().length()
                  && tag.startsWith(p.value())
                  && tag.charAt(p.value().length()) == '.')) {
            return true;
          }
          break;
      }
    }
    return false;
  }
}
