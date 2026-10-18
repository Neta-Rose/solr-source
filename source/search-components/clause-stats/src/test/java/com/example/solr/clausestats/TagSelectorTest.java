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

import org.apache.lucene.tests.util.LuceneTestCase;
import org.apache.solr.common.SolrException;

/** The {@code clauseStats.tags} pattern-matching table, and tag validation. */
public class TagSelectorTest extends LuceneTestCase {

  public void testExactMatch() {
    TagSelector s = TagSelector.parse("recency");
    assertTrue(s.selects("recency"));
    assertFalse(s.selects("recency.decay"));
    assertFalse(s.selects("content"));
    assertFalse(s.selects("recenc"));
  }

  /** The deliberate distinction: {@code content.*} excludes the bare "content" node. */
  public void testPrefixWildcardExcludesTheBareNode() {
    TagSelector s = TagSelector.parse("content.*");
    assertTrue(s.selects("content.phrase"));
    assertTrue(s.selects("content.terms"));
    assertFalse("content.* must not match the bare node", s.selects("content"));
    assertFalse(s.selects("contentx.phrase"));
    assertFalse(s.selects("other.phrase"));
  }

  /** ...while {@code content.**} includes it. */
  public void testSubtreeWildcardIncludesTheBareNode() {
    TagSelector s = TagSelector.parse("content.**");
    assertTrue("content.** must match the bare node", s.selects("content"));
    assertTrue(s.selects("content.phrase"));
    assertTrue(s.selects("content.phrase.exact"));
    assertFalse(s.selects("contentx"));
    assertFalse(s.selects("recency"));
  }

  public void testStarMatchesEverything() {
    for (TagSelector s : new TagSelector[] {TagSelector.parse("*"), TagSelector.parse(null),
        TagSelector.parse(""), TagSelector.ALL}) {
      assertTrue(s.selects("anything"));
      assertTrue(s.selects("a.b.c"));
      assertSame("collapses to the shared ALL instance", TagSelector.ALL, s);
    }
  }

  public void testCsvCombination() {
    TagSelector s = TagSelector.parse("content.**,recency");
    assertTrue(s.selects("content"));
    assertTrue(s.selects("content.phrase"));
    assertTrue(s.selects("recency"));
    assertFalse(s.selects("freshness"));
  }

  public void testCsvWithWhitespaceAndEmptyEntries() {
    TagSelector s = TagSelector.parse(" content.* , , recency ");
    assertTrue(s.selects("content.phrase"));
    assertTrue(s.selects("recency"));
    assertFalse(s.selects("content"));
  }

  /** A "*" anywhere in the list subsumes the rest. */
  public void testStarAnywhereSubsumesTheList() {
    TagSelector s = TagSelector.parse("recency,*");
    assertSame(TagSelector.ALL, s);
    assertTrue(s.selects("anything"));
  }

  public void testValidateAcceptsLegalTags() {
    assertEquals("recency", TagSelector.validate("recency"));
    assertEquals("content.phrase", TagSelector.validate("content.phrase"));
    assertEquals("a_b-c.d1", TagSelector.validate("a_b-c.d1"));
    assertEquals("x".repeat(128), TagSelector.validate("x".repeat(128)));
  }

  /** A missing tag is a 400: never a silent default. */
  public void testValidateRejectsMissingTag() {
    for (String bad : new String[] {null, ""}) {
      SolrException e = expectThrows(SolrException.class, () -> TagSelector.validate(bad));
      assertEquals(SolrException.ErrorCode.BAD_REQUEST.code, e.code());
    }
  }

  public void testValidateRejectsMalformedTag() {
    for (String bad : new String[] {"has space", "has/slash", "has:colon", "x".repeat(129), "é"}) {
      SolrException e = expectThrows(SolrException.class, () -> TagSelector.validate(bad));
      assertEquals("rejecting " + bad, SolrException.ErrorCode.BAD_REQUEST.code, e.code());
    }
  }
}
