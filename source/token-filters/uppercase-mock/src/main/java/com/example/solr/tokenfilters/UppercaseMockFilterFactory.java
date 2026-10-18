package com.example.solr.tokenfilters;

import org.apache.lucene.analysis.TokenFilterFactory;
import org.apache.lucene.analysis.TokenStream;
import java.util.Collections;
import java.util.Map;

public final class UppercaseMockFilterFactory extends TokenFilterFactory {

    public static final String NAME = "uppercaseMock";

    public UppercaseMockFilterFactory() {
        super(Collections.emptyMap());
    }

    public UppercaseMockFilterFactory(Map<String, String> args) {
        super(args);
        if (!args.isEmpty()) {
            throw new IllegalArgumentException("Unknown parameters: " + args);
        }
    }

    @Override
    public UppercaseMockFilter create(TokenStream input) {
        return new UppercaseMockFilter(input);
    }
}
