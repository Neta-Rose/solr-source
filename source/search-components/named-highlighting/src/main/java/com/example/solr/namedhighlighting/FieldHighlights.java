package com.example.solr.namedhighlighting;

import java.util.SortedMap;

/**
 * One field of one document: the formatted highlights of the whole query, and of each named query
 * with at least one passage, keyed by name.
 */
record FieldHighlights(Object highlights, SortedMap<String, Object> byName) {}
