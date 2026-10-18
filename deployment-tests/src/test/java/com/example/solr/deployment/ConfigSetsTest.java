package com.example.solr.deployment;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.solr.testing.EmbeddedSolr;
import com.example.solr.testing.Responses;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Every config set under {@code configs/} must load against the plugin jars as built. */
class ConfigSetsTest {

  static List<Path> configSets() throws IOException {
    try (Stream<Path> entries = Files.list(Path.of(System.getProperty("configs.dir")))) {
      return entries.filter(Files::isDirectory).sorted().toList();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("configSets")
  void loadsAndAnswersQueries(Path configSet) throws IOException {
    try (EmbeddedSolr solr = EmbeddedSolr.start(configSet)) {
      assertThat(Responses.numFound(solr.query(params("q", "*:*")))).isZero();
    }
  }
}
