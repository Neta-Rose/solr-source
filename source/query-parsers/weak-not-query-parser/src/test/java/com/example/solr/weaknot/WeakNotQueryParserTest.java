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
package com.example.solr.weaknot;

import org.apache.solr.SolrTestCaseJ4;
import org.apache.solr.common.SolrException;
import org.junit.BeforeClass;
import org.junit.Test;

/** End-to-end tests for the {@code {!weakNot}} local-param parser, run through a real core. */
public class WeakNotQueryParserTest extends SolrTestCaseJ4 {

  @BeforeClass
  public static void beforeClass() throws Exception {
    initCore("solrconfig.xml", "schema.xml", getFile("solr"));

    // group "core": the running example from the module's javadoc/README.
    doc("1", "core", "iron man is best");
    doc("2", "core", "i love to dig iron");
    doc("3", "core", "iron man is digging iron");

    // group "plain": no not= at all -- weakNot must behave like an ordinary term query.
    doc("10", "plain", "iron man is best");
    doc("11", "plain", "no metal here");

    // group "multi": several not= phrases combine (SpanOrQuery across exclusions), and a doc can
    // shed every exclusion and still have a free "iron" left over.
    doc("20", "multi", "iron man saves the day");
    doc("21", "multi", "white iron ore deposit");
    doc("22", "multi", "the iron shield of doom");
    doc("23", "multi", "pure iron ingot for sale");
    doc("24", "multi", "iron man wears a white iron plated iron shield");
    doc("25", "multi", "iron man wears a white iron plated iron shield and carries extra iron");

    // group "slop": the not= phrase itself tolerates a gap once slop= is raised.
    doc("50", "slop", "iron heavy man suit");

    // group "beforeAfter": before=/after= widen how much context around an excluded span also
    // gets removed.
    doc("70", "beforeAfter", "the extra iron plated iron man suit");

    // groups "wildcard"/"wildcardStar": whitespace-only analysis keeps "m3n" as one token, so a
    // wildcard exclusion word is the thing under test, not the field's own tokenization.
    docWs("30", "wildcard", "iron m3n is strong");
    docWs("31", "wildcard", "iron m3n and also iron ore");
    docWs("32", "wildcard", "iron man plain text");

    docWs("40", "wildcardStar", "iron mechanical suit");
    docWs("41", "wildcardStar", "iron mechanical suit and iron plating");

    assertU(commit());
  }

  private static void doc(String id, String group, String content) {
    assertU(adoc("id", id, "group", group, "content", content));
  }

  private static void docWs(String id, String group, String content) {
    assertU(adoc("id", id, "group", group, "content_ws", content));
  }

  // --------------------------------------------------------------------------------- core case

  /** The exact scenario from the prompt: "iron", soft-excluding "iron man", keeps docs 2 and 3. */
  @Test
  public void testSoftExcludesOnlyTheOccurrenceInsideThePhrase() throws Exception {
    assertQ(
        req("q", "{!weakNot f=content not=\"iron man\"}iron", "fq", "group:core"),
        "//*[@numFound='2']",
        "//doc/str[@name='id'][.='2']",
        "//doc/str[@name='id'][.='3']");
  }

  /** A plain MUST_NOT would have thrown doc 3 away too; that is exactly the gap weakNot closes. */
  @Test
  public void testDocWithBothThePhraseAndAFreeOccurrenceIsKept() throws Exception {
    assertQ(
        req("q", "{!weakNot f=content not=\"iron man\"}iron", "fq", "group:core", "fq", "id:3"),
        "//*[@numFound='1']");
  }

  // ------------------------------------------------------------------------------ no exclusions

  /** With no not=, weakNot is just an ordinary term query on the field. */
  @Test
  public void testNoNotClausesBehavesAsPlainTermQuery() throws Exception {
    assertQ(
        req("q", "{!weakNot f=content}iron", "fq", "group:plain"),
        "//*[@numFound='1']",
        "//doc/str[@name='id'][.='10']");
  }

  // ------------------------------------------------------------------------- multiple exclusions

  /**
   * Several not= phrases combine, and a document only drops out once every occurrence of the
   * include term is covered by some exclusion -- one surviving free occurrence is enough to keep
   * it (doc 25 sheds three separate exclusions and still matches on its fourth "iron").
   */
  @Test
  public void testMultipleNotPhrasesCombine() throws Exception {
    assertQ(
        req(
            "q",
                "{!weakNot f=content not=\"iron man\" not=\"white iron\" not=\"iron shield\"}iron",
            "fq", "group:multi"),
        "//*[@numFound='2']",
        "//doc/str[@name='id'][.='23']",
        "//doc/str[@name='id'][.='25']");
  }

  // --------------------------------------------------------------------------------- wildcards

  /** not="iron m?n" catches both the "man" and the leetspeak "m3n" spelling. */
  @Test
  public void testSingleCharWildcardInNotPhrase() throws Exception {
    assertQ(
        req("q", "{!weakNot f=content_ws not=\"iron m?n\"}iron", "fq", "group:wildcard"),
        "//*[@numFound='1']",
        "//doc/str[@name='id'][.='31']");
  }

  /** not="iron m*" catches any word starting with 'm', same idea with the multi-char wildcard. */
  @Test
  public void testMultiCharWildcardInNotPhrase() throws Exception {
    assertQ(
        req("q", "{!weakNot f=content_ws not=\"iron m*\"}iron", "fq", "group:wildcardStar"),
        "//*[@numFound='1']",
        "//doc/str[@name='id'][.='41']");
  }

  // -------------------------------------------------------------------------------------- slop

  /** slop= lets the exclusion phrase itself tolerate a gap ("iron heavy man" ~ "iron man"). */
  @Test
  public void testPhraseSlopWidensWhatTheNotPhraseMatches() throws Exception {
    assertQ(
        "iron/man adjacent required by default, so the intervening word keeps the doc",
        req("q", "{!weakNot f=content not=\"iron man\"}iron", "fq", "group:slop"),
        "//*[@numFound='1']");
    assertQ(
        "slop=1 lets \"iron man\" match across the one-word gap, removing the doc's only \"iron\"",
        req("q", "{!weakNot f=content not=\"iron man\" slop=1}iron", "fq", "group:slop"),
        "//*[@numFound='0']");
  }

  // ---------------------------------------------------------------------------- before/after

  /** before= extends exclusion to include-term occurrences just before an excluded span, not only inside it. */
  @Test
  public void testBeforeWidensExcludedContext() throws Exception {
    assertQ(
        "before=0 (default): the earlier, free \"iron\" is untouched by the \"iron man\" exclusion",
        req("q", "{!weakNot f=content not=\"iron man\"}iron", "fq", "group:beforeAfter"),
        "//*[@numFound='1']");
    assertQ(
        "before=5: now wide enough to also swallow the earlier \"iron\", leaving no free occurrence",
        req("q", "{!weakNot f=content not=\"iron man\" before=5}iron", "fq", "group:beforeAfter"),
        "//*[@numFound='0']");
  }

  // ------------------------------------------------------------------------------------ errors

  @Test
  public void testUnknownFieldIsBadRequest() {
    assertQEx(
        "an unknown field must be rejected",
        req("q", "{!weakNot f=doesNotExist}iron"),
        SolrException.ErrorCode.BAD_REQUEST);
  }

  @Test
  public void testMissingQueryTextIsBadRequest() {
    assertQEx(
        "no v= and no trailing text must be rejected",
        req("q", "{!weakNot f=content}"),
        SolrException.ErrorCode.BAD_REQUEST);
  }

  @Test
  public void testNegativeSlopIsBadRequest() {
    assertQEx(
        "a negative before must be rejected",
        req("q", "{!weakNot f=content before=-1}iron"),
        SolrException.ErrorCode.BAD_REQUEST);
  }
}
