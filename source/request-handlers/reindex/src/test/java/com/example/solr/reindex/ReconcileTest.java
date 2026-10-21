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
      @ForAll("side") Map<String, Long> after,
      @ForAll("side") Map<String, Long> copied) {
    List<Reconcile.Row> rows =
        Reconcile.join(iterator(target), iterator(before), iterator(after), iterator(copied))
            .toList();
    Set<String> expected = new TreeSet<>(SortedIds.ORDER);
    expected.addAll(target.keySet());
    expected.addAll(before.keySet());
    expected.addAll(after.keySet());
    expected.addAll(copied.keySet());
    assertThat(rows).extracting(Reconcile.Row::id).containsExactlyElementsOf(expected);
    rows.forEach(
        row -> {
          assertThat(row.target()).isEqualTo(Optional.ofNullable(target.get(row.id())));
          assertThat(row.before()).isEqualTo(Optional.ofNullable(before.get(row.id())));
          assertThat(row.after()).isEqualTo(Optional.ofNullable(after.get(row.id())));
          assertThat(row.copied()).isEqualTo(Optional.ofNullable(copied.get(row.id())));
        });
  }

  @Nested
  class ConvergeDecisions {

    private static final long MARK = 100;
    private final Reconcile.Marks marks = new Reconcile.Marks(MARK, false);
    private final Reconcile.Marks cleaning = new Reconcile.Marks(MARK, true);

    @Test
    void treatsCopyWritesAsOwnedAndEverythingElseAfterTheMarkAsLive() {
      assertThat(marks.liveOnTarget(row(v(150), v(1), v(1), v(150)))).isFalse();
      assertThat(marks.liveOnTarget(row(v(160), v(1), v(1), v(150)))).isTrue();
      assertThat(marks.liveOnTarget(row(v(160), v(1), v(1), none()))).isTrue();
      assertThat(marks.liveOnTarget(row(v(160), v(1), v(1), v(CopyLedger.SEEN)))).isTrue();
      assertThat(marks.liveOnTarget(row(v(50), v(1), v(1), none()))).isFalse();
    }

    @Test
    void keepsDocumentsTheSourceStillHasUnchanged() {
      Reconcile.Row row = row(v(150), v(1), v(1), v(150));
      assertThat(marks.refresh(row)).isFalse();
      assertThat(marks.goneAtSource(row)).isFalse();
      assertThat(cleaning.goneAtSource(row)).isFalse();
    }

    @Test
    void refreshesCopiesOfDocumentsTheSourceChangedDuringTheRun() {
      assertThat(marks.refresh(row(v(150), v(1), v(2), v(150)))).isTrue();
      assertThat(marks.refresh(row(v(50), none(), v(2), none()))).isTrue();
    }

    @Test
    void neverRefreshesALiveTargetWriteMadeDuringTheCopy() {
      assertThat(marks.refresh(row(v(160), v(1), v(2), v(150)))).isFalse();
      assertThat(marks.refresh(row(v(160), v(1), v(2), v(CopyLedger.SEEN)))).isFalse();
    }

    @Test
    void sweepsCopiesOfDocumentsTheSourceDeletedDuringTheRun() {
      assertThat(marks.goneAtSource(row(v(150), v(1), none(), v(150)))).isTrue();
      assertThat(marks.goneAtSource(row(v(50), v(1), none(), none()))).isTrue();
    }

    @Test
    void neverSweepsALiveTargetWrite() {
      Reconcile.Row live = row(v(160), v(1), none(), v(150));
      assertThat(marks.goneAtSource(live)).isFalse();
      assertThat(cleaning.goneAtSource(live)).isFalse();
      assertThat(cleaning.goneAtSource(row(v(160), none(), none(), none()))).isFalse();
    }

    @Test
    void keepsTargetOnlyDocumentsUnlessCleaning() {
      Reconcile.Row row = row(v(50), none(), none(), none());
      assertThat(marks.goneAtSource(row)).isFalse();
      assertThat(cleaning.goneAtSource(row)).isTrue();
    }

    @Test
    void reportsOnlyDocumentsTheCopyNeverSaw() {
      assertThat(marks.missing(row(none(), none(), v(1), none()))).isTrue();
      assertThat(marks.missing(row(none(), v(1), v(1), v(150)))).isFalse();
      assertThat(marks.missing(row(none(), v(1), v(1), v(CopyLedger.SEEN)))).isFalse();
      assertThat(marks.missing(row(v(10), none(), v(1), none()))).isFalse();
      assertThat(marks.missing(row(none(), v(1), none(), none()))).isFalse();
    }

    @Test
    void treatsTombstonesNewerThanTheMarkAsLiveDeletes() {
      assertThat(marks.deletedLive(-150)).isTrue();
      assertThat(marks.deletedLive(-50)).isFalse();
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
    return row(target, before ? v(1) : none(), after ? v(1) : none(), none());
  }

  private static Reconcile.Row row(
      Optional<Long> target, Optional<Long> before, Optional<Long> after, Optional<Long> copied) {
    return new Reconcile.Row("id", target, before, after, copied);
  }

  private static Optional<Long> v(long version) {
    return Optional.of(version);
  }

  private static Optional<Long> none() {
    return Optional.empty();
  }

  private static Iterator<IdVersion> iterator(Map<String, Long> side) {
    TreeMap<String, Long> sorted = new TreeMap<>(SortedIds.ORDER);
    sorted.putAll(side);
    List<IdVersion> entries = new ArrayList<>();
    sorted.forEach((id, version) -> entries.add(new IdVersion(id, version)));
    return entries.iterator();
  }
}
