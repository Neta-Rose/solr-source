package com.example.solr.testing;

import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.util.Objects;

final class ConfigSets {

  private ConfigSets() {}

  static Path fromClasspath(String resource) {
    URL url =
        Objects.requireNonNull(
            Thread.currentThread().getContextClassLoader().getResource(resource),
            () -> "config set not found on the classpath: " + resource);
    try {
      return Path.of(url.toURI());
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException(e);
    }
  }
}
