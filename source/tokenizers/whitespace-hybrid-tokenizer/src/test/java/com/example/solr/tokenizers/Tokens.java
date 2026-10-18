package com.example.solr.tokenizers;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;

record Tokens(List<Token> tokens, int finalOffset) {

  record Token(String term, int start, int end) {}

  static Tokens of(Tokenizer tokenizer, String text) {
    CharTermAttribute term = tokenizer.addAttribute(CharTermAttribute.class);
    OffsetAttribute offset = tokenizer.addAttribute(OffsetAttribute.class);
    List<Token> tokens = new ArrayList<>();
    try {
      tokenizer.setReader(new StringReader(text));
      tokenizer.reset();
      while (tokenizer.incrementToken()) {
        tokens.add(new Token(term.toString(), offset.startOffset(), offset.endOffset()));
      }
      tokenizer.end();
      int finalOffset = offset.endOffset();
      tokenizer.close();
      return new Tokens(tokens, finalOffset);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  List<String> terms() {
    return tokens.stream().map(Token::term).toList();
  }
}
