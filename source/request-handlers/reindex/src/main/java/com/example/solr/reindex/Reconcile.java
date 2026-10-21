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

  record Row(String id, Optional<Long> target, Optional<Long> before, Optional<Long> after) {

    long targetVersion() {
      return target.map(Math::abs).orElse(0L);
    }

    boolean changedAtSource() {
      return after.isPresent() && !after.equals(before);
    }
  }

  record Marks(long copy, long converge, boolean clean) {

    boolean liveOnTarget(long version) {
      return Math.abs(version) > converge;
    }

    boolean refresh(Row row) {
      return row.target().isPresent()
          && row.changedAtSource()
          && !liveOnTarget(row.targetVersion());
    }

    boolean missing(Row row) {
      return row.after().isPresent() && row.target().isEmpty();
    }

    boolean goneAtSource(Row row) {
      return row.target().isPresent()
          && row.after().isEmpty()
          && !liveOnTarget(row.targetVersion())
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
      Iterator<IdVersion> target, Iterator<IdVersion> before, Iterator<IdVersion> after) {
    return StreamSupport.stream(new Aligned(target, before, after), false);
  }

  private static final class Aligned extends Spliterators.AbstractSpliterator<Row> {
    private final Peeking target;
    private final Peeking before;
    private final Peeking after;

    Aligned(Iterator<IdVersion> target, Iterator<IdVersion> before, Iterator<IdVersion> after) {
      super(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL | Spliterator.DISTINCT);
      this.target = new Peeking(target);
      this.before = new Peeking(before);
      this.after = new Peeking(after);
    }

    @Override
    public boolean tryAdvance(Consumer<? super Row> action) {
      String id = smallest(smallest(target.head(), before.head()), after.head());
      if (id == null) {
        return false;
      }
      action.accept(new Row(id, target.takeIf(id), before.takeIf(id), after.takeIf(id)));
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
