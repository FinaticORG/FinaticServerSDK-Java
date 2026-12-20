// Hand-written (not generated).
package dev.finatic.server;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import dev.finatic.server.model.PageMeta;

/** Lazy pagination over list endpoints. Errors surface as {@link FinaticApiException} from iteration. */
public final class Pagination {
  private Pagination() {}

  /** One list response: rows plus the envelope meta. */
  public record Page<T>(List<T> rows, Map<String, Object> meta) {
    public Page {
      rows = rows == null ? List.of() : rows;
      meta = meta == null ? Map.of() : meta;
    }

    /** A page from a generated list response whose {@code success.meta} is the typed {@link PageMeta}. */
    public static <T> Page<T> of(List<T> rows, PageMeta meta) {
      Map<String, Object> map = new java.util.LinkedHashMap<>();
      if (meta != null) {
        putIfSet(map, "has_more", meta.getHasMore());
        putIfSet(map, "limit", meta.getLimit());
        putIfSet(map, "next_page_token", meta.getNextPageToken());
        putIfSet(map, "next_offset", meta.getNextOffset());
        putIfSet(map, "offset", meta.getOffset());
        putIfSet(map, "cursor", meta.getCursor());
        putIfSet(map, "sync_batch_id", meta.getSyncBatchId());
      }
      return new Page<>(rows, map);
    }

    private static void putIfSet(Map<String, Object> map, String key, Object value) {
      if (value != null) {
        map.put(key, value);
      }
    }
  }

  /** Fetches one page for a page token (null for the first page). */
  @FunctionalInterface
  public interface TokenFetcher<T> {
    Page<T> fetch(String pageToken);
  }

  /** Fetches one page for an offset (0 for the first page). */
  @FunctionalInterface
  public interface OffsetFetcher<T> {
    Page<T> fetch(int offset);
  }

  /** A lazily paged sequence; each iteration starts from the first page. */
  public interface Paged<T> extends Iterable<T> {
    /** Sequential stream over every row. */
    default Stream<T> stream() {
      return StreamSupport.stream(spliterator(), false);
    }
  }

  /** Error code when {@code has_more} is true but there is no usable cursor to continue with. */
  public static final String PAGINATION_STALLED = "PAGINATION_STALLED";

  private static FinaticApiException stalled(String why) {
    return new FinaticApiException(0, PAGINATION_STALLED,
        "finatic: listing incomplete: has_more is true but " + why, null, null, null);
  }

  /**
   * Follows {@code meta.next_page_token} while {@code meta.has_more} is true. A missing, empty or
   * already-seen token throws {@link FinaticApiException} with code {@link #PAGINATION_STALLED}
   * instead of ending early, so a truncated listing never looks complete.
   */
  public static <T> Paged<T> byPageToken(TokenFetcher<T> fetcher) {
    return () -> new PageIterator<T>() {
      private String token;
      private final java.util.Set<String> seen = new java.util.HashSet<>();

      @Override
      Page<T> first() {
        return fetcher.fetch(null);
      }

      @Override
      Page<T> next(Page<T> page) {
        if (!Boolean.TRUE.equals(page.meta().get("has_more"))) {
          return null;
        }
        Object next = page.meta().get("next_page_token");
        if (!(next instanceof String) || ((String) next).isEmpty()) {
          throw stalled("next_page_token is missing");
        }
        if (!seen.add((String) next)) {
          throw stalled("next_page_token repeats an earlier page");
        }
        token = (String) next;
        return fetcher.fetch(token);
      }
    };
  }

  /**
   * Follows {@code meta.next_offset} while {@code meta.has_more} is true. A missing or
   * non-advancing offset throws {@link FinaticApiException} with code {@link #PAGINATION_STALLED}.
   */
  public static <T> Paged<T> byOffset(OffsetFetcher<T> fetcher) {
    return () -> new PageIterator<T>() {
      private int offset;

      @Override
      Page<T> first() {
        return fetcher.fetch(0);
      }

      @Override
      Page<T> next(Page<T> page) {
        if (!Boolean.TRUE.equals(page.meta().get("has_more"))) {
          return null;
        }
        Object next = page.meta().get("next_offset");
        if (!(next instanceof Number)) {
          throw stalled("next_offset is missing");
        }
        if (((Number) next).intValue() <= offset) {
          throw stalled("next_offset does not advance");
        }
        offset = ((Number) next).intValue();
        return fetcher.fetch(offset);
      }
    };
  }

  private abstract static class PageIterator<T> implements Iterator<T> {
    private Page<T> page;
    private Iterator<T> rows = Collections.emptyIterator();
    private boolean started;
    private boolean done;

    abstract Page<T> first();

    abstract Page<T> next(Page<T> page);

    @Override
    public boolean hasNext() {
      while (!rows.hasNext()) {
        if (done) {
          return false;
        }
        Page<T> nextPage = started ? next(page) : first();
        started = true;
        if (nextPage == null) {
          done = true;
          return false;
        }
        page = nextPage;
        rows = nextPage.rows().iterator();
      }
      return true;
    }

    @Override
    public T next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return rows.next();
    }
  }
}
