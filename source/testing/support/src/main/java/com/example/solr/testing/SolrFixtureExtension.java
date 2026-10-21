package com.example.solr.testing;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Starts a Solr fixture once for the class that registers it. Nested test classes inherit the
 * registration and must share the running instance rather than start and stop their own.
 */
abstract class SolrFixtureExtension implements SolrFixture, BeforeAllCallback, AfterAllCallback {

  private String owner;

  @Override
  public final void beforeAll(ExtensionContext context) throws Exception {
    if (owner == null) {
      owner = context.getUniqueId();
      start();
    }
  }

  @Override
  public final void afterAll(ExtensionContext context) throws Exception {
    if (context.getUniqueId().equals(owner)) {
      owner = null;
      stop();
    }
  }

  abstract void start() throws Exception;

  abstract void stop() throws Exception;
}
