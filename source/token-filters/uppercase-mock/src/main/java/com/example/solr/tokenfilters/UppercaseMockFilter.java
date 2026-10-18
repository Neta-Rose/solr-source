package com.example.solr.tokenfilters;

import org.apache.lucene.analysis.TokenFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import java.io.IOException;

public final class UppercaseMockFilter extends TokenFilter {

    private final CharTermAttribute termAttr = addAttribute(CharTermAttribute.class);

    UppercaseMockFilter(TokenStream input) {
        super(input);
    }

    @Override
    public boolean incrementToken() throws IOException {
        if (!input.incrementToken()) {
            return false;
        }
        char[] buffer = termAttr.buffer();
        int length = termAttr.length();
        for (int i = 0; i < length; i++) {
            buffer[i] = Character.toUpperCase(buffer[i]);
        }
        return true;
    }
}
