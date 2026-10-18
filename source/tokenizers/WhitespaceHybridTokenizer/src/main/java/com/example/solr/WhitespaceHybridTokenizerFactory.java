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
package com.example.solr;

import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.TokenizerFactory;
import org.apache.lucene.analysis.util.UnicodeProps;
import org.apache.lucene.util.AttributeFactory;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.function.IntPredicate;

import static org.apache.lucene.analysis.standard.StandardTokenizer.MAX_TOKEN_LENGTH_LIMIT;

/**
 * Factory for {@link WhitespaceHybridTokenizer}.
 *
 * Flags:
 *   rule           "java" ({@link Character#isWhitespace(int)}, the default) or "unicode" (the
 *                  Unicode whitespace property) selects the whitespace definition.
 *   maxTokenLen    maximum token length, 1..{@value
 *                  org.apache.lucene.analysis.standard.StandardTokenizer#MAX_TOKEN_LENGTH_LIMIT};
 *                  defaults to {@value WhitespaceHybridTokenizer#DEFAULT_MAX_TOKEN_LEN}.
 *   softInterrupt  when true (the default) an oversized run is cut at its last delimiter; when
 *                  false it is cut exactly at maxTokenLen.
 *
 * The delimiter rule for oversized runs is {@link #isDelimiter(int)}; it defaults to every
 * non-alphanumeric code point. Subclass and override it to define a different rule.
 */
public class WhitespaceHybridTokenizerFactory extends TokenizerFactory {

  public static final String NAME = "whitespaceHybrid";

  private static final String RULE_JAVA = "java";
  private static final String RULE_UNICODE = "unicode";
  private static final Collection<String> RULE_NAMES = Arrays.asList(RULE_JAVA, RULE_UNICODE);

  private final IntPredicate isWhitespace;
  private final int maxTokenLen;
  private final boolean softInterrupt;

  public WhitespaceHybridTokenizerFactory(Map<String, String> args) {
    super(args);
    final String rule = get(args, "rule", RULE_NAMES, RULE_JAVA);
    maxTokenLen = getInt(args, "maxTokenLen", WhitespaceHybridTokenizer.DEFAULT_MAX_TOKEN_LEN);
    softInterrupt = getBoolean(args, "softInterrupt", true);
    if (maxTokenLen <= 0 || maxTokenLen > MAX_TOKEN_LENGTH_LIMIT) {
      throw new IllegalArgumentException(
          "maxTokenLen must be greater than 0 and less than "
              + MAX_TOKEN_LENGTH_LIMIT
              + ": "
              + maxTokenLen);
    }
    isWhitespace = RULE_UNICODE.equals(rule) ? UnicodeProps.WHITESPACE::get : Character::isWhitespace;
    if (!args.isEmpty()) {
      throw new IllegalArgumentException("Unknown parameters: " + args);
    }
  }

  /** Copied from {@link org.apache.lucene.analysis.core.WhitespaceTokenizerFactory}. */
  public WhitespaceHybridTokenizerFactory() {
    throw defaultCtorException();
  }

  protected boolean isDelimiter(int codePoint) {
    return !Character.isLetterOrDigit(codePoint);
  }

  @Override
  public Tokenizer create(AttributeFactory factory) {
    return new WhitespaceHybridTokenizer(
        factory, maxTokenLen, softInterrupt, isWhitespace, this::isDelimiter);
  }
}
