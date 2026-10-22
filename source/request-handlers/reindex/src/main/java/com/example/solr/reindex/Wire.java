package com.example.solr.reindex;

final class Wire {

  static final String COMMAND = "command";
  static final String JOB = "job";
  static final String SNAPSHOT = "snapshot";
  static final String SCOPE_QUERY = "scope.q";
  static final String SCOPE_FILTER = "scope.fq";
  static final String SCOPE_RANGE = "scope.range";
  static final String SCOPE_ROUTE_FIELD = "scope.routeField";
  static final String SCOPE_NOW = "scope.now";
  static final String SLICES = "slices";
  static final String FROM = "from";
  static final String TO = "to";
  static final String CURSOR = "cursor";
  static final String AFTER = "after";
  static final String MAX = "max";
  static final String IDS = "ids";
  static final String FILE = "file";
  static final String OFFSET = "offset";
  static final String LENGTH = "length";
  static final String LEASE = "lease";
  static final String PHASE = "phase";
  static final String STEP = "step";
  static final String SPEC = "spec";

  static final String DOCS = "docs";
  static final String NEXT = "next";
  static final String COUNT = "count";
  static final String VERSIONS = "versions";
  static final String HASHES = "hashes";
  static final String NEWER = "newer";
  static final String FIELDS = "fields";
  static final String SKIPPED = "skipped";
  static final String BYTES = "bytes";
  static final String STATE = "state";
  static final String RESULT = "result";
  static final String ERROR = "error";

  private Wire() {}
}
