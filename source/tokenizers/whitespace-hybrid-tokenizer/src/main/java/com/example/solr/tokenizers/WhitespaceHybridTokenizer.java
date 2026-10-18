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

import static org.apache.lucene.analysis.standard.StandardTokenizer.MAX_TOKEN_LENGTH_LIMIT;

import java.io.IOException;
import java.util.Objects;
import java.util.function.IntPredicate;
import org.apache.lucene.analysis.CharacterUtils;
import org.apache.lucene.analysis.CharacterUtils.CharacterBuffer;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.util.AttributeFactory;

/**
 * Splits on whitespace like {@code WhitespaceTokenizer}, but never emits a token longer than {@code
 * maxTokenLen}. An oversized run is cut and the remainder is tokenized again as a fresh run, so it
 * is cut again if it is still too long.
 *
 * <p>With {@code softInterrupt} the cut falls on the last delimiter of the run, which starts the
 * remainder: {@code https://host.com/a/b/c/end} becomes {@code https://host.com/a/b/c} and {@code
 * /end}. Without it, or when the run has no usable delimiter, the cut falls exactly at {@code
 * maxTokenLen}. The reading loop is adapted from Lucene's {@code CharTokenizer}.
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
  private final char[] carry;

  private int offset;
  private int bufferIndex;
  private int dataLen;
  private int finalOffset;
  private int codePointOffset;
  private int carryLength;
  private int carryCursor;
  private int carryOffset;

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
    this.maxTokenLen = validateMaxTokenLen(maxTokenLen);
    this.softInterrupt = softInterrupt;
    this.isWhitespace = Objects.requireNonNull(isWhitespace);
    this.isDelimiter = Objects.requireNonNull(isDelimiter);
    this.carry = new char[maxTokenLen + 4];
  }

  static int validateMaxTokenLen(int maxTokenLen) {
    if (maxTokenLen <= 0 || maxTokenLen > MAX_TOKEN_LENGTH_LIMIT) {
      throw new IllegalArgumentException(
          "maxTokenLen must be in [1, " + MAX_TOKEN_LENGTH_LIMIT + "], got: " + maxTokenLen);
    }
    return maxTokenLen;
  }

  @Override
  public boolean incrementToken() throws IOException {
    clearAttributes();
    int length = 0;
    int start = -1;
    char[] buffer = termAtt.buffer();
    while (true) {
      int codePoint = nextCodePoint();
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
          return emitWithinLimit(start, length, buffer);
        }
      } else if (length > 0) {
        emit(start, length);
        return true;
      }
    }
  }

  private boolean emitWithinLimit(int start, int length, char[] buffer) throws IOException {
    int lookahead = nextCodePoint();
    if (lookahead == END_OF_INPUT || isWhitespace.test(lookahead)) {
      emit(start, length);
      return true;
    }
    int cut = cutPoint(buffer, length);
    int remainder = length - cut;
    System.arraycopy(buffer, cut, carry, 0, remainder);
    carryLength = remainder + Character.toChars(lookahead, carry, remainder);
    carryCursor = 0;
    carryOffset = start + cut;
    emit(start, cut);
    return true;
  }

  private int cutPoint(char[] buffer, int length) {
    if (!softInterrupt) {
      return length;
    }
    int lastDelimiter = lastDelimiterIndex(buffer, length);
    return lastDelimiter >= 1 ? lastDelimiter : length;
  }

  private int lastDelimiterIndex(char[] buffer, int length) {
    int last = -1;
    for (int index = 0; index < length; ) {
      int codePoint = Character.codePointAt(buffer, index, length);
      if (isDelimiter.test(codePoint)) {
        last = index;
      }
      index += Character.charCount(codePoint);
    }
    return last;
  }

  private int nextCodePoint() throws IOException {
    if (carryCursor < carryLength) {
      int codePoint = Character.codePointAt(carry, carryCursor, carryLength);
      codePointOffset = carryOffset + carryCursor;
      carryCursor += Character.charCount(codePoint);
      return codePoint;
    }
    return readCodePoint();
  }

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
    int codePoint = Character.codePointAt(ioBuffer.getBuffer(), bufferIndex, dataLen);
    codePointOffset = offset + bufferIndex;
    bufferIndex += Character.charCount(codePoint);
    return codePoint;
  }

  private void emit(int start, int length) {
    termAtt.setLength(length);
    finalOffset = correctOffset(start + length);
    offsetAtt.setOffset(correctOffset(start), finalOffset);
  }

  @Override
  public void end() throws IOException {
    super.end();
    offsetAtt.setOffset(finalOffset, finalOffset);
  }

  @Override
  public void reset() throws IOException {
    super.reset();
    offset = 0;
    bufferIndex = 0;
    dataLen = 0;
    finalOffset = 0;
    codePointOffset = 0;
    carryLength = 0;
    carryCursor = 0;
    carryOffset = 0;
    ioBuffer.reset();
  }
}
