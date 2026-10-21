package com.example.solr.reindex;

import java.util.ArrayList;
import java.util.List;

record IdVersion(String id, long version) {

  static List<Object> encode(List<IdVersion> page) {
    List<String> ids = new ArrayList<>(page.size());
    List<Long> versions = new ArrayList<>(page.size());
    page.forEach(
        entry -> {
          ids.add(entry.id());
          versions.add(entry.version());
        });
    return List.of(ids, versions);
  }

  static List<IdVersion> decode(List<String> ids, List<Long> versions) {
    List<IdVersion> page = new ArrayList<>(ids.size());
    for (int i = 0; i < ids.size(); i++) {
      page.add(new IdVersion(ids.get(i), versions.get(i)));
    }
    return page;
  }
}
