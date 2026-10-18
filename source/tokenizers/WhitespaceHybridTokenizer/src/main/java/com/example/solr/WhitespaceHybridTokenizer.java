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

import org.apache.lucene.analysis.CharacterUtils;
import org.apache.lucene.analysis.CharacterUtils.CharacterBuffer;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.util.AttributeFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.function.IntPredicate;

import static org.apache.lucene.analysis.standard.StandardTokenizer.MAX_TOKEN_LENGTH_LIMIT;

/**
 * Splits text on whitespace, exactly like WhitespaceTokenizer, as long as each run stays within
 * maxTokenLen.
 *
 * When a run grows past maxTokenLen (a long URL, a base64 blob, ...) it is broken in two: the
 * largest possible prefix is emitted as a single token, and everything after the cut flows back
 * through the normal whitespace path as if it were a fresh token. That remainder is therefore
 * re-broken the same way if it is still too long, so token buffers always stay bounded.
 *
 * The cut position depends on softInterrupt:
 *   - true:  cut at the last delimiter inside the prefix, so no word is split. For
 *            "https://host.com/a/b/c/end" this preserves "https://host.com/a/b/c" and lets the
 *            remainder "/end" continue separately.
 *   - false: cut exactly at maxTokenLen.
 *
 * isDelimiter only chooses where an oversized run is cut; it never splits an in-limit token. Keeping
 * the delimiter run attached to the emitted prefix lets a following WordDelimiterGraphFilter do the
 * punctuation splitting. A code point is part of a token when isWhitespace returns false for it.
 */
public final class WhitespaceHybridTokenizer extends Tokenizer {

  public static final int DEFAULT_MAX_TOKEN_LEN = 255;

  private static final int IO_BUFFER_SIZE = 4096;
  private static final int END_OF_INPUT = -1;

  private final int maxTokenLen;
  private final boolean softInterrupt;
  private final IntPredicate isWhitespace;
  private final IntPredicate isDelimiter;

  private final CharTermAttribute termAtt = addAttribute(CharTermAttribute.class);
  private final OffsetAttribute offsetAtt = addAttribute(OffsetAttribute.class);
  private final CharacterBuffer ioBuffer = CharacterUtils.newCharacterBuffer(IO_BUFFER_SIZE);

  private int offset = 0;
  private int bufferIndex = 0;
  private int dataLen = 0;
  private int finalOffset = 0;
  private int codePointOffset = 0;

  private final char[] carry;
  private int carryLength = 0;
  private int carryCursor = 0;
  private int carryOffset = 0;

  public WhitespaceHybridTokenizer(
      int maxTokenLen, boolean softInterrupt, IntPredicate isWhitespace, IntPredicate isDelimiter) {
    this(DEFAULT_TOKEN_ATTRIBUTE_FACTORY, maxTokenLen, softInterrupt, isWhitespace, isDelimiter);
  }

  public WhitespaceHybridTokenizer(
      AttributeFactory factory,
      int maxTokenLen,
      boolean softInterrupt,
      IntPredicate isWhitespace,
      IntPredicate isDelimiter) {
    super(factory);
    if (maxTokenLen <= 0 || maxTokenLen > MAX_TOKEN_LENGTH_LIMIT) {
      throw new IllegalArgumentException(
          "maxTokenLen must be greater than 0 and less than "
              + MAX_TOKEN_LENGTH_LIMIT
              + ": "
              + maxTokenLen);
    }
    this.maxTokenLen = maxTokenLen;
    this.softInterrupt = softInterrupt;
    this.isWhitespace = Objects.requireNonNull(isWhitespace);
    this.isDelimiter = Objects.requireNonNull(isDelimiter);
    this.carry = new char[maxTokenLen + 4];
  }

  @Override
  public boolean incrementToken() throws IOException {
    clearAttributes();
    return readToken();
  }

  /** Adapted from {@link org.apache.lucene.analysis.util.CharTokenizer#incrementToken()}. */
  private boolean readToken() throws IOException {
    int length = 0;
    int start = -1;
    char[] buffer = termAtt.buffer();
    while (true) {
      final int codePoint = nextCodePoint();
      if (codePoint == END_OF_INPUT) {
        if (length > 0) {
          emit(start, length);
          return true;
        }
        finalOffset = correctOffset(offset);
        return false;
      }
      if (!isWhitespace.test(codePoint)) {
        if (length == 0) {
          start = codePointOffset;
        } else if (length >= buffer.length - 1) {
          buffer = termAtt.resizeBuffer(2 + length);
        }
        length += Character.toChars(codePoint, buffer, length);
        if (length >= maxTokenLen) {
          return breakOversizedRun(start, length, buffer);
        }
      } else if (length > 0) {
        emit(start, length);
        return true;
      }
    }
  }

  /**
   * The run reached maxTokenLen. One code point of lookahead tells an in-limit run that simply ends
   * here from a genuinely oversized one; only the latter is cut and partially carried forward.
   */
  private boolean breakOversizedRun(int start, int length, char[] buffer) throws IOException {
    final int lookahead = nextCodePoint();
    if (lookahead == END_OF_INPUT || isWhitespace.test(lookahead)) {
      emit(start, length);
      return true;
    }
    final int cut = cutPoint(buffer, length);
    final int sliceLength = length - cut;
    System.arraycopy(buffer, cut, carry, 0, sliceLength);
    carryLength = sliceLength + Character.toChars(lookahead, carry, sliceLength);
    carryCursor = 0;
    carryOffset = start + cut;
    emit(start, cut);
    return true;
  }

  private int cutPoint(char[] buffer, int length) {
    if (!softInterrupt) {
      return length;
    }
    final int lastDelimiter = lastDelimiterIndex(buffer, length);
    return lastDelimiter >= 1 ? lastDelimiter : length;
  }

  private int lastDelimiterIndex(char[] buffer, int length) {
    int result = -1;
    int index = 0;
    while (index < length) {
      final int codePoint = Character.codePointAt(buffer, index, length);
      if (isDelimiter.test(codePoint)) {
        result = index;
      }
      index += Character.charCount(codePoint);
    }
    return result;
  }

  private int nextCodePoint() throws IOException {
    if (carryCursor < carryLength) {
      final int codePoint = Character.codePointAt(carry, carryCursor, carryLength);
      codePointOffset = carryOffset + carryCursor;
      carryCursor += Character.charCount(codePoint);
      return codePoint;
    }
    return readCodePoint();
  }

  /** Copied from the buffer-fill loop of {@link org.apache.lucene.analysis.util.CharTokenizer#incrementToken()}. */
  private int readCodePoint() throws IOException {
    if (bufferIndex >= dataLen) {
      offset += dataLen;
      CharacterUtils.fill(ioBuffer, input);
      if (ioBuffer.getLength() == 0) {
        dataLen = 0;
        return END_OF_INPUT;
      }
      dataLen = ioBuffer.getLength();
      bufferIndex = 0;
    }
    final int codePoint = Character.codePointAt(ioBuffer.getBuffer(), bufferIndex, dataLen);
    codePointOffset = offset + bufferIndex;
    bufferIndex += Character.charCount(codePoint);
    return codePoint;
  }

  private void emit(int start, int length) {
    termAtt.setLength(length);
    offsetAtt.setOffset(correctOffset(start), finalOffset = correctOffset(start + length));
  }

  @Override
  public void end() throws IOException {
    super.end();
    offsetAtt.setOffset(finalOffset, finalOffset);
  }

  @Override
  public void reset() throws IOException {
    super.reset();
    bufferIndex = 0;
    offset = 0;
    dataLen = 0;
    finalOffset = 0;
    codePointOffset = 0;
    carryLength = 0;
    carryCursor = 0;
    carryOffset = 0;
    ioBuffer.reset();
  }
}
