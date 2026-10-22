package com.example.solr.reindex;

import java.util.Arrays;
import java.util.Locale;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;

enum Mode {
  REPROCESS,
  MIRROR,
  REPAIR;

  static Mode parse(String value) {
    return Arrays.stream(values())
        .filter(mode -> mode.wireName().equals(value.toLowerCase(Locale.ROOT)))
        .findFirst()
        .orElseThrow(
            () ->
                new SolrException(
                    ErrorCode.BAD_REQUEST,
                    "Unknown mode '" + value + "', expected reprocess, mirror or repair"));
  }

  String wireName() {
    return name().toLowerCase(Locale.ROOT);
  }
}
