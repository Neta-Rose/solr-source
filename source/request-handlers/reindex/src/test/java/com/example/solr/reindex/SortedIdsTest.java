package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.apache.lucene.util.BytesRef;
import org.junit.jupiter.api.Test;

class SortedIdsTest {

  @Provide
  static Arbitrary<String> ids() {
    return Arbitraries.oneOf(
        Arbitraries.strings().alpha().numeric().ofMinLength(1).ofMaxLength(12),
        Arbitraries.strings()
            .all()
            .ofMinLength(1)
            .ofMaxLength(6)
            .filter(SortedIdsTest::wellFormed));
  }

  @Property
  void orderMatchesTheIndexedTermOrder(@ForAll("ids") String a, @ForAll("ids") String b) {
    int expected =
        new BytesRef(a.getBytes(StandardCharsets.UTF_8))
            .compareTo(new BytesRef(b.getBytes(StandardCharsets.UTF_8)));
    assertThat(Integer.signum(SortedIds.ORDER.compare(a, b))).isEqualTo(Integer.signum(expected));
  }

  @Property
  void mergeYieldsTheSortedUnionOfDisjointStreams(
      @ForAll("idSets") Set<String> ids, @ForAll @IntRange(min = 1, max = 5) int streams) {
    List<List<IdVersion>> parts = new ArrayList<>();
    IntStream.range(0, streams).forEach(i -> parts.add(new ArrayList<>()));
    List<String> sorted = ids.stream().sorted(SortedIds.ORDER).toList();
    for (int i = 0; i < sorted.size(); i++) {
      parts
          .get(Math.floorMod(sorted.get(i).hashCode(), streams))
          .add(new IdVersion(sorted.get(i), i));
    }
    List<String> merged = new ArrayList<>();
    SortedIds.merge(parts.stream().map(List::iterator).toList())
        .forEachRemaining(entry -> merged.add(entry.id()));
    assertThat(merged).containsExactlyElementsOf(sorted);
  }

  @Provide
  static Arbitrary<Set<String>> idSets() {
    return ids()
        .set()
        .ofMaxSize(200)
        .map(
            set -> {
              TreeSet<String> ordered = new TreeSet<>(SortedIds.ORDER);
              ordered.addAll(set);
              return ordered;
            });
  }

  @Test
  void pagedIteratorFollowsCursorsUntilExhausted() {
    List<IdVersion> all =
        IntStream.range(0, 25).mapToObj(i -> new IdVersion("id-%03d".formatted(i), i)).toList();
    List<Optional<String>> cursors = new ArrayList<>();
    Iterator<IdVersion> paged =
        SortedIds.paged(
            cursor -> {
              cursors.add(cursor);
              int start = cursor.map(c -> Integer.parseInt(c.substring(3)) + 1).orElse(0);
              List<IdVersion> page = all.subList(start, Math.min(start + 10, all.size()));
              boolean last = start + 10 >= all.size();
              return new IdPages.Page(
                  page, List.of(), last ? Optional.empty() : Optional.of(page.getLast().id()));
            });
    List<IdVersion> seen = new ArrayList<>();
    paged.forEachRemaining(seen::add);
    assertThat(seen).containsExactlyElementsOf(all);
    assertThat(cursors)
        .containsExactly(Optional.empty(), Optional.of("id-009"), Optional.of("id-019"));
  }

  @Test
  void pagedIteratorSkipsEmptyIntermediatePages() {
    Iterator<String[]> pages =
        Arrays.asList(new String[] {}, new String[] {"a"}, new String[] {}).iterator();
    Iterator<IdVersion> paged =
        SortedIds.paged(
            cursor -> {
              String[] page = pages.next();
              return new IdPages.Page(
                  Arrays.stream(page).map(id -> new IdVersion(id, 1)).toList(),
                  List.of(),
                  pages.hasNext() ? Optional.of("cursor") : Optional.empty());
            });
    List<String> seen = new ArrayList<>();
    paged.forEachRemaining(entry -> seen.add(entry.id()));
    assertThat(seen).containsExactly("a");
  }

  private static boolean wellFormed(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
          return false;
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        return false;
      }
    }
    return true;
  }
}
