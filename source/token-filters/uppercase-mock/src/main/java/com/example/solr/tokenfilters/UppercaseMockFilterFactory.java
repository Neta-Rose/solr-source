package com.example.solr.tokenfilters;

import java.util.Map;
import org.apache.lucene.analysis.TokenFilterFactory;
import org.apache.lucene.analysis.TokenStream;

/** Factory for {@link UppercaseMockFilter}, registered as {@value #NAME}. */
public final class UppercaseMockFilterFactory extends TokenFilterFactory {

  public static final String NAME = "uppercaseMock";

  public UppercaseMockFilterFactory(Map<String, String> args) {
    super(args);
    if (!args.isEmpty()) {
      throw new IllegalArgumentException("Unknown parameters: " + args);
    }
  }

  /** Required by Lucene's SPI loader; never used to create instances. */
  public UppercaseMockFilterFactory() {
    throw defaultCtorException();
  }

  @Override
  public TokenStream create(TokenStream input) {
    return new UppercaseMockFilter(input);
  }
}
