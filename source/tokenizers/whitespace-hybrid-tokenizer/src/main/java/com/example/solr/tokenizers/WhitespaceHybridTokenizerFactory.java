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
package com.example.solr.tokenizers;

import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.TokenizerFactory;
import org.apache.lucene.analysis.util.UnicodeProps;
import org.apache.lucene.util.AttributeFactory;

/**
 * Factory for {@link WhitespaceHybridTokenizer}, registered as {@value #NAME}.
 *
 * <ul>
 *   <li>{@code rule}: {@code java} ({@link Character#isWhitespace(int)}, default) or {@code
 *       unicode} (the Unicode White_Space property).
 *   <li>{@code maxTokenLen}: 1 to 1048576, default {@value
 *       WhitespaceHybridTokenizer#DEFAULT_MAX_TOKEN_LEN}.
 *   <li>{@code softInterrupt}: cut oversized runs at their last non-alphanumeric code point
 *       (default {@code true}) rather than exactly at {@code maxTokenLen}.
 * </ul>
 */
public final class WhitespaceHybridTokenizerFactory extends TokenizerFactory {

  public static final String NAME = "whitespaceHybrid";

  private static final String RULE_JAVA = "java";
  private static final String RULE_UNICODE = "unicode";

  private final IntPredicate isWhitespace;
  private final int maxTokenLen;
  private final boolean softInterrupt;

  public WhitespaceHybridTokenizerFactory(Map<String, String> args) {
    super(args);
    String rule = get(args, "rule", List.of(RULE_JAVA, RULE_UNICODE), RULE_JAVA);
    maxTokenLen =
        WhitespaceHybridTokenizer.validateMaxTokenLen(
            getInt(args, "maxTokenLen", WhitespaceHybridTokenizer.DEFAULT_MAX_TOKEN_LEN));
    softInterrupt = getBoolean(args, "softInterrupt", true);
    isWhitespace =
        RULE_UNICODE.equals(rule) ? UnicodeProps.WHITESPACE::get : Character::isWhitespace;
    if (!args.isEmpty()) {
      throw new IllegalArgumentException("Unknown parameters: " + args);
    }
  }

  /** Required by Lucene's SPI loader; never used to create instances. */
  public WhitespaceHybridTokenizerFactory() {
    throw defaultCtorException();
  }

  @Override
  public Tokenizer create(AttributeFactory factory) {
    return new WhitespaceHybridTokenizer(
        factory,
        maxTokenLen,
        softInterrupt,
        isWhitespace,
        codePoint -> !Character.isLetterOrDigit(codePoint));
  }
}
