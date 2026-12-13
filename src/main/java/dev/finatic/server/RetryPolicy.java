// Hand-written (not generated).
package dev.finatic.server;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoubleSupplier;

/** Retry policy shared by every Finatic SDK. */
public final class RetryPolicy {
  /** Retries after the first attempt. */
  public static final int DEFAULT_MAX_RETRIES = 3;
  /** First backoff ceiling; doubles per attempt. */
  public static final Duration BASE_DELAY = Duration.ofMillis(500);
  /** Cap on the exponential backoff ceiling. */
  public static final Duration MAX_BACKOFF = Duration.ofSeconds(8);
  /** Longest Retry-After the SDK waits for; a longer one returns the response as is. */
  public static final Duration RETRY_AFTER_MAX = Duration.ofSeconds(60);

  static final Set<Integer> RETRYABLE_STATUSES = Set.of(429, 502, 503, 504);
  private static final Set<String> IDEMPOTENT = Set.of("GET", "HEAD", "OPTIONS");
  private static final Set<String> KEYED = Set.of("POST", "PUT", "PATCH", "DELETE");

  private RetryPolicy() {}

  /**
   * GET/HEAD/OPTIONS always; POST/PUT/PATCH/DELETE only with a non-empty Idempotency-Key.
   *
   * @param method HTTP method
   * @param headers request headers
   * @return whether the request may be sent again without risking a duplicate effect
   */
  public static boolean isRetryableRequest(String method, HttpHeaders headers) {
    String verb = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
    if (IDEMPOTENT.contains(verb)) {
      return true;
    }
    if (KEYED.contains(verb)) {
      return headers.firstValue("Idempotency-Key").map(v -> !v.isBlank()).orElse(false);
    }
    return false;
  }

  /** Whether a status code is retried (429/502/503/504). */
  public static boolean isRetryableStatus(int status) {
    return RETRYABLE_STATUSES.contains(status);
  }

  /**
   * Parses Retry-After (delta-seconds or HTTP-date).
   *
   * @param value header value, may be null
   * @param now current instant
   * @return the wait, or empty when missing or unparseable
   */
  public static Optional<Duration> parseRetryAfter(String value, Instant now) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    String text = value.trim();
    try {
      double seconds = Double.parseDouble(text);
      if (Double.isNaN(seconds) || Double.isInfinite(seconds)) {
        return Optional.empty();
      }
      return Optional.of(Duration.ofMillis(Math.round(Math.max(0, seconds) * 1000)));
    } catch (NumberFormatException ignored) {
      // fall through to HTTP-date
    }
    try {
      Instant when = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
      Duration wait = Duration.between(now, when);
      return Optional.of(wait.isNegative() ? Duration.ZERO : wait);
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }

  /**
   * Full-jitter exponential backoff for retry number {@code attempt} (0-based): uniform in
   * [0, min(8s, 0.5s * 2^attempt)).
   */
  public static Duration backoffDelay(int attempt, DoubleSupplier random) {
    long ceiling = MAX_BACKOFF.toMillis();
    if (attempt < 5) {
      ceiling = Math.min(ceiling, BASE_DELAY.toMillis() << attempt);
    }
    return Duration.ofMillis((long) (random.getAsDouble() * ceiling));
  }
}
