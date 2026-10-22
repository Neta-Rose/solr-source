package com.example.solr.reindex;

import java.util.Arrays;
import java.util.Locale;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;

enum Command {
  START("start"),
  STATUS("status"),
  ABORT("abort"),
  SOURCE_DESCRIBE("source.describe"),
  SOURCE_PIN("source.pin"),
  SOURCE_SCOPE("source.scope"),
  SOURCE_DOCS("source.docs"),
  SOURCE_IDS("source.ids"),
  SOURCE_FETCH("source.fetch"),
  SOURCE_EXISTS("source.exists"),
  SOURCE_DIGESTS("source.digests"),
  SOURCE_MANIFEST("source.manifest"),
  SOURCE_FILE("source.file"),
  SOURCE_RELEASE("source.release"),
  SOURCE_RENEW("source.renew"),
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

  boolean nodeOnly() {
    return wireName.startsWith("target.");
  }

  boolean idempotent() {
    return switch (this) {
      case START, ABORT, SOURCE_PIN, TARGET_RUN -> false;
      default -> true;
    };
  }

  static Command parse(String value) {
    String normalized = value.toLowerCase(Locale.ROOT);
    return Arrays.stream(values())
        .filter(command -> command.wireName.equals(normalized))
        .findFirst()
        .orElseThrow(
            () ->
                new SolrException(
                    ErrorCode.BAD_REQUEST,
                    "Unknown command '"
                        + value
                        + "', expected one of "
                        + Arrays.stream(values()).map(Command::wireName).toList()));
  }
}
