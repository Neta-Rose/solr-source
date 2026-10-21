package com.example.solr.reindex;

import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

final class SortedIds {

  static final Comparator<String> ORDER = SortedIds::compareCodePoints;

  private SortedIds() {}

  static Iterator<IdVersion> paged(Function<Optional<String>, IdPages.Page> fetch) {
    return paged(fetch, Runnable::run);
  }

  static Iterator<IdVersion> paged(
      Function<Optional<String>, IdPages.Page> fetch, Executor prefetcher) {
    return new Iterator<>() {
      private Iterator<IdVersion> page = List.<IdVersion>of().iterator();
      private CompletableFuture<IdPages.Page> pending =
          CompletableFuture.supplyAsync(() -> fetch.apply(Optional.empty()), prefetcher);

      @Override
      public boolean hasNext() {
        while (!page.hasNext() && pending != null) {
          IdPages.Page current = Rpc.join(pending);
          pending =
              current
                  .next()
                  .map(
                      cursor ->
                          CompletableFuture.supplyAsync(
                              () -> fetch.apply(Optional.of(cursor)), prefetcher))
                  .orElse(null);
          page = current.ids().iterator();
        }
        return page.hasNext();
      }

      @Override
      public IdVersion next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        return page.next();
      }
    };
  }

  static Iterator<IdVersion> merge(List<Iterator<IdVersion>> streams) {
    if (streams.size() == 1) {
      return streams.getFirst();
    }
    PriorityQueue<Head> heads =
        new PriorityQueue<>(Comparator.comparing((Head h) -> h.current.id(), ORDER));
    streams.stream().filter(Iterator::hasNext).map(Head::new).forEach(heads::add);
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return !heads.isEmpty();
      }

      @Override
      public IdVersion next() {
        Head head = heads.poll();
        if (head == null) {
          throw new NoSuchElementException();
        }
        IdVersion value = head.current;
        if (head.stream.hasNext()) {
          head.current = head.stream.next();
          heads.add(head);
        }
        return value;
      }
    };
  }

  static int compareCodePoints(String left, String right) {
    int i = 0;
    int j = 0;
    while (i < left.length() && j < right.length()) {
      int a = left.codePointAt(i);
      int b = right.codePointAt(j);
      if (a != b) {
        return Integer.compare(a, b);
      }
      i += Character.charCount(a);
      j += Character.charCount(b);
    }
    return Integer.compare(left.length() - i, right.length() - j);
  }

  private static final class Head {
    private final Iterator<IdVersion> stream;
    private IdVersion current;

    Head(Iterator<IdVersion> stream) {
      this.stream = stream;
      this.current = stream.next();
    }
  }
}
