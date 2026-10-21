package com.example.solr.reindex;

import java.util.Arrays;
import java.util.Locale;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;

enum Command {
  START("start"),
  STATUS("status"),
  ABORT("abort"),
  SOURCE_PIN("source.pin"),
  SOURCE_SCOPE("source.scope"),
  SOURCE_DOCS("source.docs"),
  SOURCE_IDS("source.ids"),
  SOURCE_FETCH("source.fetch"),
  SOURCE_EXISTS("source.exists"),
  SOURCE_MANIFEST("source.manifest"),
  SOURCE_FILE("source.file"),
  SOURCE_RELEASE("source.release"),
  TARGET_DESCRIBE("target.describe"),
  TARGET_RUN("target.run"),
  TARGET_STATUS("target.status"),
  TARGET_ABORT("target.abort");

  private final String wireName;

  Command(String wireName) {
    this.wireName = wireName;
  }

  String wireName() {
    return wireName;
  }

  boolean internal() {
    return wireName.indexOf('.') > 0;
  }

  static Command parse(String value) {
    String normalized = value.toLowerCase(Locale.ROOT);
    return Arrays.stream(values())
        .filter(command -> command.wireName.equals(normalized))
        .findFirst()
        .orElseThrow(
            () -> new SolrException(ErrorCode.BAD_REQUEST, "Unknown command '" + value + "'"));
  }
}
