package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ReconcileTest {

  @Provide
  static Arbitrary<Map<String, Long>> side() {
    return Arbitraries.maps(
            Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(3),
            Arbitraries.longs().between(-50, 50).filter(v -> v != 0))
        .ofMaxSize(40);
  }

  @Property
  void joinAlignsEveryIdExactlyOnceInOrder(
      @ForAll("side") Map<String, Long> target,
      @ForAll("side") Map<String, Long> before,
      @ForAll("side") Map<String, Long> after) {
    List<Reconcile.Row> rows =
        Reconcile.join(iterator(target), iterator(before), iterator(after)).toList();
    Set<String> expected = new TreeSet<>(SortedIds.ORDER);
    expected.addAll(target.keySet());
    expected.addAll(before.keySet());
    expected.addAll(after.keySet());
    assertThat(rows).extracting(Reconcile.Row::id).containsExactlyElementsOf(expected);
    rows.forEach(
        row -> {
          assertThat(row.target()).isEqualTo(Optional.ofNullable(target.get(row.id())));
          assertThat(row.before()).isEqualTo(Optional.ofNullable(before.get(row.id())));
          assertThat(row.after()).isEqualTo(Optional.ofNullable(after.get(row.id())));
        });
  }

  @Nested
  class ConvergeDecisions {

    private final Reconcile.Marks marks = new Reconcile.Marks(100, 200, false);
    private final Reconcile.Marks cleaning = new Reconcile.Marks(100, 200, true);

    @Test
    void keepsDocumentsTheSourceStillHas() {
      Reconcile.Row row = row(Optional.of(50L), Optional.of(1L), Optional.of(1L));
      assertThat(marks.goneAtSource(row)).isFalse();
      assertThat(cleaning.goneAtSource(row)).isFalse();
      assertThat(marks.refresh(row)).isFalse();
    }

    @Test
    void sweepsDocumentsTheSourceDeletedDuringTheRun() {
      assertThat(marks.goneAtSource(row(Optional.of(50L), Optional.of(1L), Optional.empty())))
          .isTrue();
    }

    @Test
    void sweepsCopiesOfDocumentsTheSourceDeletedEvenWhenWrittenAfterTheCopyMark() {
      assertThat(marks.goneAtSource(row(Optional.of(150L), Optional.of(1L), Optional.empty())))
          .isTrue();
    }

    @Test
    void keepsTargetOnlyDocumentsUnlessCleaning() {
      Reconcile.Row row = row(Optional.of(150L), Optional.empty(), Optional.empty());
      assertThat(marks.goneAtSource(row)).isFalse();
      assertThat(cleaning.goneAtSource(row)).isTrue();
    }

    @Test
    void neverTouchesDocumentsChangedOnTheTargetAfterTheConvergeMark() {
      Reconcile.Row gone = row(Optional.of(250L), Optional.of(1L), Optional.empty());
      Reconcile.Row changed = row(Optional.of(250L), Optional.of(1L), Optional.of(2L));
      assertThat(marks.goneAtSource(gone)).isFalse();
      assertThat(cleaning.goneAtSource(gone)).isFalse();
      assertThat(marks.refresh(changed)).isFalse();
    }

    @Test
    void refreshesDocumentsTheSourceChangedDuringTheRun() {
      assertThat(marks.refresh(row(Optional.of(50L), Optional.of(1L), Optional.of(2L)))).isTrue();
      assertThat(marks.refresh(row(Optional.of(50L), Optional.empty(), Optional.of(2L)))).isTrue();
      assertThat(marks.refresh(row(Optional.empty(), Optional.of(1L), Optional.of(2L)))).isFalse();
    }

    @Test
    void reportsDocumentsTheTargetLacks() {
      assertThat(marks.missing(row(Optional.empty(), Optional.empty(), Optional.of(1L)))).isTrue();
      assertThat(marks.missing(row(Optional.of(10L), Optional.empty(), Optional.of(1L)))).isFalse();
      assertThat(marks.missing(row(Optional.empty(), Optional.of(1L), Optional.empty()))).isFalse();
    }

    @Test
    void treatsTombstoneVersionsByMagnitude() {
      assertThat(marks.liveOnTarget(-250)).isTrue();
      assertThat(marks.liveOnTarget(-150)).isFalse();
    }
  }

  @Nested
  class DiffDecisions {

    private final Reconcile.DiffMarks marks = new Reconcile.DiffMarks(100);

    @Test
    void missingWhenOnlyTheSourceHasIt() {
      assertThat(marks.missing(row(Optional.empty(), true, false))).isTrue();
      assertThat(marks.missing(row(Optional.of(1L), true, false))).isFalse();
    }

    @Test
    void extraOnlyForTargetDocumentsOlderThanTheMark() {
      assertThat(marks.extra(row(Optional.of(50L), false, false))).isTrue();
      assertThat(marks.extra(row(Optional.of(150L), false, false))).isFalse();
      assertThat(marks.extra(row(Optional.of(50L), true, false))).isFalse();
    }
  }

  private static Reconcile.Row row(Optional<Long> target, boolean before, boolean after) {
    return row(
        target,
        before ? Optional.of(1L) : Optional.empty(),
        after ? Optional.of(1L) : Optional.empty());
  }

  private static Reconcile.Row row(
      Optional<Long> target, Optional<Long> before, Optional<Long> after) {
    return new Reconcile.Row("id", target, before, after);
  }

  private static Iterator<IdVersion> iterator(Map<String, Long> side) {
    TreeMap<String, Long> sorted = new TreeMap<>(SortedIds.ORDER);
    sorted.putAll(side);
    List<IdVersion> entries = new ArrayList<>();
    sorted.forEach((id, version) -> entries.add(new IdVersion(id, version)));
    return entries.iterator();
  }
}
