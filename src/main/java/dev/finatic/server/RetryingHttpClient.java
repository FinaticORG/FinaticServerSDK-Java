// Hand-written (not generated).
package dev.finatic.server;

import java.io.Closeable;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * An {@link HttpClient} that adds {@code X-Finatic-SDK} to every request and retries idempotent
 * requests ({@link RetryPolicy#isRetryableRequest}) on 429/502/503/504 and connection errors, with
 * full-jitter backoff and Retry-After (up to 60s). Writes without an Idempotency-Key are never
 * retried. {@code sendAsync} adds the header but does not retry.
 */
public class RetryingHttpClient extends HttpClient {
  /** Sleeps between attempts; replaceable in tests. */
  @FunctionalInterface
  public interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  private final HttpClient delegate;
  private final int maxRetries;
  private final Sleeper sleeper;
  private final DoubleSupplier random;
  private final Supplier<Instant> clock;
  private UnaryOperator<HttpRequest> requestFilter = UnaryOperator.identity();

  /**
   * @param delegate client that performs the requests
   * @param maxRetries retries after the first attempt (0 disables)
   */
  public RetryingHttpClient(HttpClient delegate, int maxRetries) {
    this(delegate, maxRetries, d -> Thread.sleep(d.toMillis()),
        () -> ThreadLocalRandom.current().nextDouble(), Instant::now);
  }

  RetryingHttpClient(HttpClient delegate, int maxRetries, Sleeper sleeper, DoubleSupplier random,
      Supplier<Instant> clock) {
    this.delegate = delegate;
    this.maxRetries = Math.max(0, maxRetries);
    this.sleeper = sleeper;
    this.random = random;
    this.clock = clock;
  }

  /** Retries after the first attempt. */
  public int maxRetries() {
    return maxRetries;
  }

  /** Applied to every request before it is sent (used for per-route credentials). */
  RetryingHttpClient requestFilter(UnaryOperator<HttpRequest> filter) {
    this.requestFilter = filter;
    return this;
  }

  private HttpRequest prepare(HttpRequest request) {
    request.headers().firstValue("Idempotency-Key").ifPresent(key -> {
      if (key.isBlank()) {
        throw new FinaticApiException(0, "idempotency_key_required",
            "Idempotency-Key must not be empty", null, null, null);
      }
    });
    return withSdkHeader(requestFilter.apply(request));
  }

  static HttpRequest withSdkHeader(HttpRequest request) {
    return HttpRequest.newBuilder(request, (name, value) -> true)
        .setHeader(dev.finatic.server.Version.SDK_HEADER_NAME, dev.finatic.server.Version.SDK_HEADER_VALUE)
        .build();
  }

  @Override
  public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
      throws IOException, InterruptedException {
    HttpRequest out = prepare(request);
    boolean retryable = maxRetries > 0 && RetryPolicy.isRetryableRequest(out.method(), out.headers());
    for (int attempt = 0; ; attempt++) {
      HttpResponse<T> response = null;
      IOException failure = null;
      try {
        response = delegate.send(out, handler);
      } catch (IOException e) {
        failure = e;
      }
      Duration delay = null;
      if (retryable && attempt < maxRetries) {
        if (response != null && RetryPolicy.isRetryableStatus(response.statusCode())) {
          Optional<Duration> wait = RetryPolicy.parseRetryAfter(
              response.headers().firstValue("Retry-After").orElse(null), clock.get());
          if (wait.isEmpty()) {
            delay = RetryPolicy.backoffDelay(attempt, random);
          } else if (wait.get().compareTo(RetryPolicy.RETRY_AFTER_MAX) <= 0) {
            delay = wait.get();
          }
        } else if (failure != null) {
          // No response at all: connection refused/reset, DNS, timeout.
          delay = RetryPolicy.backoffDelay(attempt, random);
        }
      }
      if (delay == null) {
        if (failure != null) {
          throw failure;
        }
        return response;
      }
      if (response != null && response.body() instanceof Closeable) {
        try {
          ((Closeable) response.body()).close();
        } catch (IOException ignored) {
          // discarding a body we will not read
        }
      }
      sleeper.sleep(delay);
    }
  }

  @Override
  public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
      HttpResponse.BodyHandler<T> handler) {
    return delegate.sendAsync(prepare(request), handler);
  }

  @Override
  public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
      HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
    return delegate.sendAsync(prepare(request), handler, push);
  }

  @Override public Optional<CookieHandler> cookieHandler() { return delegate.cookieHandler(); }
  @Override public Optional<Duration> connectTimeout() { return delegate.connectTimeout(); }
  @Override public Redirect followRedirects() { return delegate.followRedirects(); }
  @Override public Optional<ProxySelector> proxy() { return delegate.proxy(); }
  @Override public SSLContext sslContext() { return delegate.sslContext(); }
  @Override public SSLParameters sslParameters() { return delegate.sslParameters(); }
  @Override public Optional<Authenticator> authenticator() { return delegate.authenticator(); }
  @Override public Version version() { return delegate.version(); }
  @Override public Optional<Executor> executor() { return delegate.executor(); }
}
