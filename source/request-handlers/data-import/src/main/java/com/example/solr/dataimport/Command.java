package com.example.solr.dataimport;

import java.util.Arrays;
import java.util.Locale;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;

enum Command {
  FULL_IMPORT("full-import", false),
  DELTA_IMPORT("delta-import", false),
  ABORT("abort", false),
  STATUS("status", true),
  FAILED("failed", true),
  RESOLVE("resolve", true);

  private final String value;
  private final boolean readOnly;

  Command(String value, boolean readOnly) {
    this.value = value;
    this.readOnly = readOnly;
  }

  boolean readOnly() {
    return readOnly;
  }

  static Command of(String value) {
    if (value == null) {
      return STATUS;
    }
    return Arrays.stream(values())
        .filter(command -> command.value.equals(value.toLowerCase(Locale.ROOT)))
        .findFirst()
        .orElseThrow(() -> new SolrException(ErrorCode.BAD_REQUEST, "Unknown command " + value));
  }
}
