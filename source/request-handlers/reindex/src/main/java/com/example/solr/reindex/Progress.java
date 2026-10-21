package com.example.solr.reindex;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

final class Progress {

  final LongAdder expected = new LongAdder();
  final LongAdder fetched = new LongAdder();
  final LongAdder written = new LongAdder();
  final LongAdder skipped = new LongAdder();
  final LongAdder deleted = new LongAdder();
  final LongAdder compared = new LongAdder();
  final LongAdder bytes = new LongAdder();

  void record(CasWriter.Outcome outcome) {
    written.add(outcome.applied());
    skipped.add(outcome.skipped());
  }

  void recordDeletes(CasWriter.Outcome outcome) {
    deleted.add(outcome.applied());
    skipped.add(outcome.skipped());
  }

  Map<String, Object> toMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("expected", expected.sum());
    map.put("fetched", fetched.sum());
    map.put("written", written.sum());
    map.put("skipped", skipped.sum());
    map.put("deleted", deleted.sum());
    map.put("compared", compared.sum());
    map.put("bytes", bytes.sum());
    return map;
  }
}
