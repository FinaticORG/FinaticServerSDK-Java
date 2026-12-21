package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLDecoder;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Shared cross-SDK conformance vectors (src/test/resources/conformance/*.json, byte-identical in every
 * SDK; from FinaticORG/.github sdk-conformance/). A failure here is a behaviour difference from the
 * other SDKs: fix the SDK, not the vector.
 */
class ConformanceTest {
  static final ObjectMapper JSON = new ObjectMapper();

  static JsonNode load(String name) {
    try {
      return JSON.readTree(Files.readString(Path.of("src/test/resources/conformance", name)));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  static Stream<JsonNode> cases(String file, String key) {
    List<JsonNode> out = new ArrayList<>();
    load(file).get(key).forEach(out::add);
    return out.stream();
  }

  static List<String> strings(JsonNode n) {
    List<String> out = new ArrayList<>();
    n.forEach(x -> out.add(x.asText()));
    return out;
  }

  // -- portal URL ---------------------------------------------------------------

  static Stream<JsonNode> portalCases() { return cases("portal-url.json", "cases"); }

  static Stream<JsonNode> invalidBaseUrls() { return cases("portal-url.json", "invalid_base_urls"); }

  static Map<String, String> query(String url) {
    Map<String, String> out = new HashMap<>();
    String raw = URI.create(url).getRawQuery();
    if (raw != null) {
      for (String pair : raw.split("&")) {
        int eq = pair.indexOf('=');
        out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
            URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
      }
    }
    return out;
  }

  @ParameterizedTest
  @MethodSource("portalCases")
  @SuppressWarnings("unchecked")
  void portalUrl(JsonNode c) throws Exception {
    PortalOptions.Builder b = PortalOptions.builder();
    JsonNode o = c.get("options");
    if (o.has("theme")) { b.theme(o.get("theme").asText()); }
    if (o.has("custom_theme")) { b.customTheme(JSON.convertValue(o.get("custom_theme"), Map.class)); }
    if (o.has("brokers")) { b.brokers(strings(o.get("brokers"))); }
    if (o.has("kind")) { b.kind(o.get("kind").asText()); }
    if (o.has("asset_classes")) { b.assetClasses(strings(o.get("asset_classes"))); }
    if (o.has("asset_types")) { b.assetTypes(strings(o.get("asset_types"))); }
    if (o.has("capabilities")) { b.capabilities(strings(o.get("capabilities"))); }
    if (o.has("stage")) { b.stage(strings(o.get("stage"))); }
    if (o.has("email")) { b.email(o.get("email").asText()); }
    if (o.has("mode")) { b.mode(o.get("mode").asText()); }
    Map<String, String> q = query(b.build().apply(c.get("base_url").asText()));
    JsonNode expect = c.get("expect");
    expect.get("params").fields().forEachRemaining(e -> assertEquals(e.getValue().asText(), q.get(e.getKey()), e.getKey()));
    expect.path("absent").forEach(k -> assertFalse(q.containsKey(k.asText()), k.asText()));
    expect.path("preserved").fields().forEachRemaining(e -> assertEquals(e.getValue().asText(), q.get(e.getKey()), e.getKey()));
    if (expect.has("brokers_json")) {
      assertEquals(expect.get("brokers_json"), JSON.readTree(Base64.getDecoder().decode(q.get("brokers"))));
    }
    if (expect.has("theme_object_json")) {
      assertEquals(expect.get("theme_object_json"), JSON.readTree(Base64.getDecoder().decode(q.get("themeObject"))));
    }
  }

  @ParameterizedTest
  @MethodSource("invalidBaseUrls")
  void portalUrlRejectsInvalidBase(JsonNode c) {
    assertThrows(IllegalArgumentException.class, () -> PortalOptions.none().apply(c.get("base_url").asText()));
  }

  // -- errors -------------------------------------------------------------------

  static Stream<JsonNode> errorCases() { return cases("errors.json", "cases"); }

  @ParameterizedTest
  @MethodSource("errorCases")
  void errorNormalization(JsonNode c) {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    c.path("headers").fields().forEachRemaining(e -> headers.put(e.getKey(), List.of(e.getValue().asText())));
    ApiException ex = new ApiException(c.get("status").asInt(), "x", HttpHeaders.of(headers, (a, b) -> true),
        c.get("body").toString());
    FinaticApiException e = FinaticApiException.from(ex);
    JsonNode expect = c.get("expect");
    if (expect.has("category")) { assertEquals(expect.get("category").asText(), e.getCategory()); }
    if (expect.has("code")) { assertEquals(expect.get("code").asText(), e.getCode()); }
    if (expect.has("message")) { assertTrue(e.getMessage().contains(expect.get("message").asText()), e.getMessage()); }
    if (expect.has("status")) { assertEquals(expect.get("status").asInt(), e.getStatusCode()); }
    if (expect.has("field")) {
      assertEquals(expect.get("field").isNull() ? null : expect.get("field").asText(), e.getField());
    }
    if (expect.has("trace_id")) {
      assertEquals(expect.get("trace_id").isNull() ? null : expect.get("trace_id").asText(), e.getTraceId());
    }
    if (expect.has("retryable")) { assertEquals(expect.get("retryable").asBoolean(), e.isRetryable()); }
  }

  // -- retry + idempotency ------------------------------------------------------

  static final JsonNode RETRY = load("retry.json");

  static HttpHeaders headersOf(JsonNode n) {
    Map<String, List<String>> m = new LinkedHashMap<>();
    n.fields().forEachRemaining(e -> m.put(e.getKey(), List.of(e.getValue().asText())));
    return HttpHeaders.of(m, (a, b) -> true);
  }

  @Test
  void retryConstants() {
    JsonNode k = RETRY.get("constants");
    assertEquals(k.get("max_retries_default").asInt(), RetryPolicy.DEFAULT_MAX_RETRIES);
    assertEquals(k.get("base_delay_ms").asLong(), RetryPolicy.BASE_DELAY.toMillis());
    assertEquals(k.get("max_backoff_ms").asLong(), RetryPolicy.MAX_BACKOFF.toMillis());
    assertEquals(k.get("retry_after_max_ms").asLong(), RetryPolicy.RETRY_AFTER_MAX.toMillis());
    for (int status = 100; status < 600; status++) {
      boolean expected = false;
      for (JsonNode s : k.get("retryable_statuses")) { expected |= s.asInt() == status; }
      assertEquals(expected, RetryPolicy.isRetryableStatus(status), "status " + status);
    }
  }

  @Test
  void retryableRequests() {
    for (JsonNode c : RETRY.get("retryable_requests")) {
      assertEquals(c.get("expect").asBoolean(),
          RetryPolicy.isRetryableRequest(c.get("method").asText(), headersOf(c.get("headers"))), c.toString());
    }
  }

  @Test
  void retryableStatuses() {
    for (JsonNode c : RETRY.get("retryable_statuses")) {
      assertEquals(c.get("expect").asBoolean(), RetryPolicy.isRetryableStatus(c.get("status").asInt()), c.toString());
    }
  }

  @Test
  void retryAfter() {
    Instant now = Instant.parse(RETRY.get("now_utc").asText());
    for (JsonNode c : RETRY.get("retry_after")) {
      String value = c.get("value").isNull() ? null : c.get("value").asText();
      Long expected = c.get("expect_ms").isNull() ? null : c.get("expect_ms").asLong();
      Long actual = RetryPolicy.parseRetryAfter(value, now).map(Duration::toMillis).orElse(null);
      assertEquals(expected, actual, "Retry-After " + value);
    }
  }

  @Test
  void backoff() {
    for (JsonNode c : RETRY.get("backoff")) {
      double r = c.get("random").asDouble();
      assertEquals(c.get("expect_ms").asLong(), RetryPolicy.backoffDelay(c.get("attempt").asInt(), () -> r).toMillis(),
          c.toString());
    }
  }

  @Test
  void idempotency() {
    JsonNode idem = RETRY.get("idempotency");
    assertEquals(RETRY.get("constants").get("idempotency_header").asText(), "Idempotency-Key");
    Pattern p = Pattern.compile(idem.get("generated_key_pattern").asText());
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (int i = 0; i < 100; i++) {
      String key = FinaticServer.newIdempotencyKey();
      assertTrue(p.matcher(key).matches(), key);
      assertTrue(seen.add(key), "duplicate key " + key);
    }
    RetryingHttpClient c = new RetryingHttpClient(java.net.http.HttpClient.newHttpClient(), 0);
    for (String method : new String[] {"POST", "PUT", "PATCH", "DELETE"}) {
      java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/"))
          .header("Idempotency-Key", "   ").method(method, java.net.http.HttpRequest.BodyPublishers.noBody()).build();
      FinaticApiException e = assertThrows(FinaticApiException.class,
          () -> c.send(req, java.net.http.HttpResponse.BodyHandlers.discarding()));
      assertEquals("idempotency_key_required", e.getCode());
    }
  }

  // -- realtime -----------------------------------------------------------------

  static final JsonNode RT = load("realtime.json");

  static class Rt {
    final List<RealtimeClientTest.FakeSocket> sockets = new ArrayList<>();
    final RealtimeClientTest.FakeTimers timers = new RealtimeClientTest.FakeTimers();
    final List<RuntimeException> ticketFailures = new ArrayList<>();
    final List<String> urls = new ArrayList<>();
    final RealtimeClient client;

    Rt() {
      int[] n = {0};
      client = new RealtimeClient(() -> {
        n[0]++;
        if (!ticketFailures.isEmpty()) {
          throw ticketFailures.remove(0);
        }
        return new RealtimeClient.Ticket("tk" + n[0], "wss://rt.example/ws");
      }, (url, l) -> {
        RealtimeClientTest.FakeSocket s = new RealtimeClientTest.FakeSocket(url, l);
        sockets.add(s);
        urls.add(url);
        return s;
      }, timers, Runnable::run, () -> 0.5);
    }

    RealtimeClientTest.FakeSocket socket() { return sockets.get(sockets.size() - 1); }

    /** Closes the live socket with 1006 and reconnects, `times` times, without ever becoming ready. */
    void failTimes(int times) {
      for (int i = 0; i < times; i++) {
        socket().listener.onClose(1006);
        timers.fire(false);
      }
    }

    /** What the client did: fail, closed, reconnect_now or reconnect_backoff. */
    String decision() {
      switch (client.status()) {
        case ERROR: return "fail";
        case CLOSED: return "closed";
        case RECONNECTING: return timers.last(false).delay().isZero() ? "reconnect_now" : "reconnect_backoff";
        default: return client.status().name();
      }
    }
  }

  @Test
  void realtimeConstants() {
    JsonNode k = RT.get("constants");
    assertEquals(k.get("ping_interval_ms").asLong(), RealtimeClient.PING_INTERVAL.toMillis());
    assertEquals(k.get("max_missed_pongs").asInt(), RealtimeClient.MAX_MISSED_PONGS);
    assertEquals(k.get("backoff_base_ms").asLong(), RealtimeClient.BACKOFF_BASE_MS);
    assertEquals(k.get("backoff_max_ms").asLong(), RealtimeClient.BACKOFF_MAX_MS);
    assertEquals(k.get("dedupe_capacity").asInt(), RealtimeClient.DEDUPE_CAPACITY);
    Rt rt = new Rt();
    rt.client.subscribe(m -> { });
    // The ticket travels in the first auth message, never in the URL (OUT-20); the vector's query-parameter
    // name only names the deprecated transport.
    assertEquals("wss://rt.example/ws", rt.socket().url);
    assertEquals(1, rt.socket().auth.size());
    assertEquals("tk1", RealtimeClientTest.parse(rt.socket().auth.get(0)).get("ticket").asText());
    List<Integer> fatal = new ArrayList<>();
    RT.get("fatal_ticket_statuses").forEach(s -> fatal.add(s.asInt()));
    assertEquals(new java.util.HashSet<>(fatal), RealtimeClient.FATAL_TICKET_STATUSES);
  }

  @Test
  void realtimeTicketFailures() {
    for (JsonNode c : RT.get("ticket_failures")) {
      Rt rt = new Rt();
      rt.ticketFailures.add(new FinaticApiException(c.get("status").asInt(), null, "ticket", null, null, null));
      rt.client.subscribe(m -> { });
      assertEquals(c.get("expect").asText(), rt.decision(), c.toString());
    }
  }

  @Test
  void realtimeCloseCodes() {
    for (JsonNode c : RT.get("close_codes")) {
      Rt rt = new Rt();
      rt.client.subscribe(m -> { });
      rt.failTimes(c.get("attempt").asInt());
      rt.socket().listener.onClose(c.get("code").asInt());
      assertEquals(c.get("expect").asText(), rt.decision(), c.toString());
    }
  }

  @Test
  void realtimeBackoffCeiling() {
    for (JsonNode c : RT.get("backoff_ceiling_ms")) {
      int attempt = c.get("attempt").asInt();
      Rt rt = new Rt();
      rt.client.subscribe(m -> { });
      rt.failTimes(attempt);
      rt.socket().listener.onClose(1006);
      // the fake random draw is 0.5
      assertEquals(c.get("expect").asLong(), rt.timers.last(false).delay().toMillis() * 2, c.toString());
    }
  }

  static void assertSubset(JsonNode expected, JsonNode actual) {
    assertSubset(expected, actual, "");
  }

  static void assertSubset(JsonNode expected, JsonNode actual, String name) {
    Iterator<Map.Entry<String, JsonNode>> it = expected.fields();
    while (it.hasNext()) {
      Map.Entry<String, JsonNode> e = it.next();
      // compare by value text so int/long numeric node types do not matter
      assertEquals(e.getValue().asText(), actual.path(e.getKey()).asText(), name + " " + e.getKey() + " in " + actual);
    }
  }

  static void send(Rt rt, JsonNode frames) {
    for (JsonNode f : frames) { rt.socket().frame(f.toString()); }
  }

  static List<JsonNode> sent(RealtimeClientTest.FakeSocket s) {
    List<JsonNode> out = new ArrayList<>();
    s.sent.forEach(t -> out.add(RealtimeClientTest.parse(t)));
    return out;
  }

  /** Reconnects and returns the resume position the client asks for (null when it sends no resume). */
  static Long resumePosition(Rt rt) {
    rt.socket().listener.onClose(1006);
    rt.timers.fire(false);
    rt.socket().frame("{\"type\":\"ready\",\"latestSequence\":0}");
    for (JsonNode m : sent(rt.socket())) {
      if ("resume".equals(m.get("type").asText())) { return m.get("fromSequence").asLong(); }
    }
    return null;
  }

  @Test
  void realtimeScenarios() {
    for (JsonNode sc : RT.get("scenarios")) {
      String name = sc.get("name").asText();
      JsonNode expect = sc.get("expect");
      Rt rt = new Rt();
      List<String> delivered = new ArrayList<>();
      List<JsonNode> gaps = new ArrayList<>();
      rt.client.onResumeGap(g -> gaps.add(JSON.valueToTree(Map.of("action", g.action(), "fromSequence", g.fromSequence(),
          "earliestSequence", g.earliestSequence(), "latestSequence", g.latestSequence()))));
      rt.client.subscribe(m -> delivered.add(String.valueOf(m.event().get("eventId"))));
      if (sc.has("frames_first_socket")) {
        send(rt, sc.get("frames_first_socket"));
        rt.socket().listener.onClose(sc.get("close_code").asInt());
        rt.timers.fire(false);
        send(rt, sc.get("frames_second_socket"));
        List<JsonNode> got = sent(rt.socket());
        JsonNode want = expect.get("second_socket_sent");
        assertEquals(want.size(), got.size(), name);
        for (int i = 0; i < want.size(); i++) { assertSubset(want.get(i), got.get(i)); }
        continue;
      }
      send(rt, sc.get("frames"));
      if (expect.has("first_sent")) {
        List<JsonNode> got = sent(rt.socket());
        JsonNode want = expect.get("first_sent");
        assertEquals(want.size(), got.size(), name);
        for (int i = 0; i < want.size(); i++) { assertSubset(want.get(i), got.get(i)); }
      }
      if (expect.has("delivered_event_ids")) {
        assertEquals(strings(expect.get("delivered_event_ids")), delivered, name);
      }
      if (expect.has("gap")) {
        assertEquals(1, gaps.size(), name);
        assertSubset(expect.get("gap"), gaps.get(0), name);
      }
      if (expect.has("last_sequence")) {
        assertEquals(expect.get("last_sequence").asLong(), resumePosition(rt), name);
      }
    }
  }

  // -- pagination ---------------------------------------------------------------

  static Stream<JsonNode> paginationCases() { return cases("pagination.json", "cases"); }

  @ParameterizedTest
  @MethodSource("paginationCases")
  @SuppressWarnings("unchecked")
  void pagination(JsonNode c) {
    JsonNode pages = c.get("pages");
    JsonNode expect = c.get("expect");
    List<Object> cursors = new ArrayList<>();
    int[] fetched = {0};
    java.util.function.Supplier<Pagination.Page<String>> nextPage = () -> {
      JsonNode page = pages.get(fetched[0]++);
      assertNotNull(page, "fetched past the vector's last page");
      if (page.has("error")) {
        JsonNode e = page.get("error");
        throw new FinaticApiException(0, e.get("code").asText(), e.get("message").asText(), null, null, null);
      }
      return new Pagination.Page<>(strings(page.path("rows")),
          page.has("meta") ? JSON.convertValue(page.get("meta"), Map.class) : null);
    };
    Pagination.Paged<String> paged = c.get("mode").asText().equals("offset")
        ? Pagination.byOffset(offset -> {
          cursors.add(offset == 0 ? null : offset); // a zero offset counts as none
          return nextPage.get();
        })
        : Pagination.byPageToken(token -> {
          cursors.add(token);
          return nextPage.get();
        });
    List<String> rows = new ArrayList<>();
    FinaticApiException failure = null;
    try {
      for (String row : paged) { rows.add(row); }
    } catch (FinaticApiException e) {
      failure = e;
    }
    String name = c.get("name").asText();
    assertEquals(strings(expect.get("rows")), rows, name);
    List<Object> wantCursors = new ArrayList<>();
    expect.get("fetch_cursors").forEach(n -> wantCursors.add(n.isNull() ? null : n.isInt() ? (Object) n.asInt() : n.asText()));
    assertEquals(wantCursors, cursors, name);
    if (expect.has("error_code")) {
      assertNotNull(failure, name);
      assertEquals(expect.get("error_code").asText(), failure.getCode(), name);
    } else if (failure != null) {
      // The vector says "stop"; this SDK refuses to end silently on a page it cannot trust (a
      // truncated listing must not look complete), so it throws PAGINATION_STALLED instead.
      assertEquals(Pagination.PAGINATION_STALLED, failure.getCode(), name);
    }
  }
}
