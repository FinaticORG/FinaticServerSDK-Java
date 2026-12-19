package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HelperLayerTest {
  static ApiException api(int status, String body, Map<String, List<String>> headers) {
    return new ApiException(status, "x", HttpHeaders.of(headers, (a, b) -> true), body);
  }

  static FinaticApiException parse(ApiException e) {
    return FinaticApiException.fromApiException(e, FinaticServer.createObjectMapper());
  }

  @Test
  void envelopeFields() {
    FinaticApiException e = parse(api(400, "{\"error\":{\"type\":\"validation\",\"code\":\"bad\",\"message\":\"nope\",\"category\":\"client\",\"field\":\"symbol\",\"details\":{\"k\":1}},\"trace_id\":\"tr1\"}",
        Map.of("Retry-After", List.of("3"))));
    assertEquals(400, e.getStatusCode());
    assertEquals("bad", e.getCode());
    assertEquals("symbol", e.getField());
    // "client" is not a stable category: normalized by status (400 -> INTERNAL)
    assertEquals("INTERNAL", e.getCategory());
    assertEquals("tr1", e.getTraceId());
    assertEquals(java.time.Duration.ofSeconds(3), e.getRetryAfter());
    assertEquals("validation", e.getDetails().get("type"));
  }

  @Test
  void fieldFallbacks() {
    assertEquals("qty", parse(api(400, "{\"error\":{\"code\":\"c\",\"message\":\"m\",\"details\":{\"field\":\"qty\"}}}", Map.of())).getField());
    assertEquals("a.b", parse(api(400, "{\"error\":{\"code\":\"c\",\"message\":\"m\",\"fields\":[{\"path\":\"a.b\"},{\"path\":\"z\"}]}}", Map.of())).getField());
    assertEquals("body.limit", parse(api(422, "{\"detail\":[{\"loc\":[\"body\",\"limit\"],\"msg\":\"x\"}]}", Map.of())).getField());
    assertNull(parse(api(400, "{\"error\":{\"code\":\"c\",\"message\":\"m\"}}", Map.of())).getField());
  }

  @Test
  void fieldFromDetailsErrorsLoc() {
    FinaticApiException e = parse(api(422, "{\"trace_id\":\"t1\",\"error\":{\"type\":\"VALIDATION\",\"code\":\"VALIDATION_ERROR\","
        + "\"message\":\"Invalid order payload for broker: assetType: Field required\",\"status\":422,"
        + "\"details\":{\"errors\":[{\"type\":\"missing\",\"loc\":[\"assetType\"],\"msg\":\"Field required\"}]}}}", Map.of()));
    assertEquals("assetType", e.getField());
    assertEquals("t1", e.getTraceId());
    assertEquals(422, e.getStatusCode());
  }

  @Test
  void publicFromConvertsGeneratedException() {
    ApiException ex = new ApiException(422, "x", java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true),
        "{\"trace_id\":\"t9\",\"error\":{\"code\":\"VALIDATION_ERROR\",\"message\":\"m\",\"details\":{\"errors\":[{\"loc\":[\"body\",\"qty\"]}]}}}");
    FinaticApiException e = FinaticApiException.from(ex);
    assertEquals("body.qty", e.getField());
    assertEquals("t9", e.getTraceId());
  }

  @Test
  void nonEnvelopeBodiesStillSurface() {
    FinaticApiException e = parse(api(502, "<html>bad gateway</html>", Map.of()));
    assertEquals(502, e.getStatusCode());
    assertEquals("INTERNAL", e.getCode());
    assertTrue(e.isRetryable());
    assertNull(e.getField());
    assertEquals("<html>bad gateway</html>", e.getDetails().get("body"));
    assertEquals(0, parse(new ApiException(new java.io.IOException("reset"))).getStatusCode());
  }

  @Test
  void paginateGenericOverTokensAndErrors() {
    List<String> asked = new ArrayList<>();
    Pagination.Paged<Integer> paged = Pagination.byPageToken(t -> {
      asked.add(String.valueOf(t));
      if (t == null) {
        return new Pagination.Page<>(List.of(1, 2), Map.of("has_more", true, "next_page_token", "a"));
      }
      throw new FinaticApiException(500, "boom", "mid-way", null, null, null);
    });
    java.util.Iterator<Integer> it = paged.iterator();
    assertEquals(1, it.next());
    assertEquals(2, it.next());
    assertThrows(FinaticApiException.class, it::hasNext);
    assertEquals(List.of("null", "a"), asked);
  }

  @Test
  void offsetStopsWhenNotAdvancing() {
    int[] calls = {0};
    long n = Pagination.<Integer>byOffset(o -> {
      calls[0]++;
      return new Pagination.Page<>(List.of(1), Map.of("has_more", true, "next_offset", 0));
    }).stream().count();
    assertEquals(1, n);
    assertEquals(1, calls[0]);
  }

  @Test
  void idempotencyKeyGeneratorAndEmptyKeyRejected() throws Exception {
    assertNotEquals(FinaticServer.newIdempotencyKey(), FinaticServer.newIdempotencyKey());
    RetryingHttpClient c = new RetryingHttpClient(java.net.http.HttpClient.newHttpClient(), 0);
    java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:1/"))
        .header("Idempotency-Key", " ").POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build();
    FinaticApiException e = assertThrows(FinaticApiException.class,
        () -> c.send(req, java.net.http.HttpResponse.BodyHandlers.discarding()));
    assertEquals("idempotency_key_required", e.getCode());
  }

  @Test
  void environmentAccessorAndTimeout() {
    FinaticServer c = FinaticServer.builder("fntc_sandbox_x").timeout(java.time.Duration.ofSeconds(5)).build();
    assertEquals(Environment.SANDBOX, c.environment());
    assertEquals(java.time.Duration.ofSeconds(5), c.apiClient().getReadTimeout());
    assertThrows(IllegalStateException.class, c::realtime);
  }
}
