package com.example.solr.reindex;

import java.util.Iterator;
import java.util.Optional;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

final class Reconcile {

  private Reconcile() {}

  record Row(
      String id,
      Optional<Long> target,
      Optional<Long> before,
      Optional<Long> after,
      Optional<Long> copied) {

    long targetVersion() {
      return target.map(Math::abs).orElse(0L);
    }

    boolean changedAtSource() {
      return after.isPresent() && !after.equals(before);
    }

    boolean seenByCopy() {
      return copied.isPresent();
    }
  }

  record Marks(long copy, boolean clean) {

    boolean liveOnTarget(Row row) {
      return row.target().isPresent()
          && row.targetVersion() > copy
          && !row.copied().equals(row.target());
    }

    boolean deletedLive(long tombstone) {
      return Math.abs(tombstone) > copy;
    }

    boolean refresh(Row row) {
      return row.target().isPresent() && row.changedAtSource() && !liveOnTarget(row);
    }

    boolean missing(Row row) {
      return row.after().isPresent() && row.target().isEmpty() && !row.seenByCopy();
    }

    boolean goneAtSource(Row row) {
      return row.target().isPresent()
          && row.after().isEmpty()
          && !liveOnTarget(row)
          && (clean || row.before().isPresent());
    }
  }

  record DiffMarks(long mark) {

    boolean missing(Row row) {
      return row.before().isPresent() && row.target().isEmpty();
    }

    boolean extra(Row row) {
      return row.target().isPresent() && row.before().isEmpty() && row.targetVersion() <= mark;
    }
  }

  static Stream<Row> join(
      Iterator<IdVersion> target,
      Iterator<IdVersion> before,
      Iterator<IdVersion> after,
      Iterator<IdVersion> copied) {
    return StreamSupport.stream(new Aligned(target, before, after, copied), false);
  }

  private static final class Aligned extends Spliterators.AbstractSpliterator<Row> {
    private final Peeking target;
    private final Peeking before;
    private final Peeking after;
    private final Peeking copied;

    Aligned(
        Iterator<IdVersion> target,
        Iterator<IdVersion> before,
        Iterator<IdVersion> after,
        Iterator<IdVersion> copied) {
      super(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL | Spliterator.DISTINCT);
      this.target = new Peeking(target);
      this.before = new Peeking(before);
      this.after = new Peeking(after);
      this.copied = new Peeking(copied);
    }

    @Override
    public boolean tryAdvance(Consumer<? super Row> action) {
      String id =
          smallest(smallest(target.head(), before.head()), smallest(after.head(), copied.head()));
      if (id == null) {
        return false;
      }
      action.accept(
          new Row(id, target.takeIf(id), before.takeIf(id), after.takeIf(id), copied.takeIf(id)));
      return true;
    }

    private static String smallest(String left, String right) {
      if (left == null) {
        return right;
      }
      if (right == null) {
        return left;
      }
      return SortedIds.ORDER.compare(left, right) <= 0 ? left : right;
    }
  }

  private static final class Peeking {
    private final Iterator<IdVersion> source;
    private IdVersion head;

    Peeking(Iterator<IdVersion> source) {
      this.source = source;
      this.head = source.hasNext() ? source.next() : null;
    }

    String head() {
      return head == null ? null : head.id();
    }

    Optional<Long> takeIf(String id) {
      if (head == null || !head.id().equals(id)) {
        return Optional.empty();
      }
      long version = head.version();
      head = source.hasNext() ? source.next() : null;
      return Optional.of(version);
    }
  }
}
