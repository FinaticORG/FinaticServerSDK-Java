package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RetryingHttpClientTest {
  HttpServer server;
  final AtomicInteger calls = new AtomicInteger();
  final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
  final List<Duration> slept = new ArrayList<>();

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  String serve(List<Integer> statuses, Map<String, String> headers) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", ex -> {
      int n = calls.incrementAndGet();
      bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      int status = n <= statuses.size() ? statuses.get(n - 1) : 200;
      if (!Version.SDK_HEADER_VALUE.equals(ex.getRequestHeaders().getFirst(Version.SDK_HEADER_NAME))) {
        status = 400;
      }
      headers.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
      ex.sendResponseHeaders(status, -1);
      ex.close();
    });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
  }

  RetryingHttpClient client(int retries) {
    return new RetryingHttpClient(HttpClient.newHttpClient(), retries, slept::add, () -> 0.5, Instant::now);
  }

  int send(RetryingHttpClient c, String method, String url, String body, String idemKey) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).method(method,
        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    if (idemKey != null) {
      b.header("Idempotency-Key", idemKey);
    }
    return c.send(b.build(), HttpResponse.BodyHandlers.ofInputStream()).statusCode();
  }

  @Test
  void retriesGetOnRetryableStatuses() throws Exception {
    for (int status : List.of(429, 502, 503, 504)) {
      calls.set(0);
      slept.clear();
      String url = serve(List.of(status, status), Map.of());
      assertEquals(200, send(client(3), "GET", url, null, null));
      assertEquals(3, calls.get());
      assertEquals(List.of(Duration.ofMillis(250), Duration.ofMillis(500)), slept);
      server.stop(0);
    }
  }

  @Test
  void doesNotRetryOtherStatuses() throws Exception {
    String url = serve(List.of(500), Map.of());
    assertEquals(500, send(client(3), "GET", url, null, null));
    assertEquals(1, calls.get());
  }

  @Test
  void writesRetriedOnlyWithIdempotencyKey() throws Exception {
    String url = serve(List.of(503, 503), Map.of());
    assertEquals(503, send(client(3), "POST", url, "{\"a\":1}", null));
    assertEquals(1, calls.get());
    assertEquals(200, send(client(3), "POST", url, "{\"a\":1}", "k1"));
    assertEquals(3, calls.get());
    assertEquals("{\"a\":1}", bodies.get(2), "body replayed on retry");
    assertFalse(RetryPolicy.isRetryableRequest("DELETE", HttpHeaders.of(Map.of("Idempotency-Key", List.of("  ")), (a, b) -> true)));
    assertFalse(RetryPolicy.isRetryableRequest("TRACE", HttpHeaders.of(Map.of(), (a, b) -> true)));
  }

  @Test
  void honorsRetryAfter() throws Exception {
    String url = serve(List.of(429), Map.of("Retry-After", "2"));
    send(client(3), "GET", url, null, null);
    assertEquals(2, calls.get());
    assertEquals(List.of(Duration.ofSeconds(2)), slept);
    server.stop(0);
    calls.set(0);
    String url2 = serve(List.of(429), Map.of("Retry-After", "61"));
    assertEquals(429, send(client(3), "GET", url2, null, null), "over 60s returns the response");
    assertEquals(1, calls.get());
  }

  @Test
  void parsesRetryAfterHttpDate() {
    Instant now = Instant.parse("2026-12-12T15:00:00Z");
    String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(5).atOffset(ZoneOffset.UTC));
    assertEquals(Duration.ofSeconds(5), RetryPolicy.parseRetryAfter(date, now).orElseThrow());
    assertTrue(RetryPolicy.parseRetryAfter("soon", now).isEmpty());
    assertTrue(RetryPolicy.parseRetryAfter(null, now).isEmpty());
  }

  @Test
  void maxRetriesAndDisable() throws Exception {
    String url = serve(List.of(503, 503, 503, 503, 503, 503), Map.of());
    assertEquals(503, send(client(3), "GET", url, null, null));
    assertEquals(4, calls.get());
    calls.set(0);
    send(client(0), "GET", url, null, null);
    assertEquals(1, calls.get());
  }

  @Test
  void retriesConnectionErrors() throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0)) {
      port = s.getLocalPort();
    }
    String url = "http://127.0.0.1:" + port + "/";
    assertThrows(IOException.class, () -> send(client(2), "GET", url, null, null));
    assertEquals(2, slept.size());
  }

  @Test
  void backoffCap() {
    assertTrue(RetryPolicy.backoffDelay(10, () -> 0.999999).compareTo(RetryPolicy.MAX_BACKOFF) <= 0);
  }
}
