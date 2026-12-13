package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class WebhooksTest {
  static final JsonNode FIXTURES;

  static {
    try {
      FIXTURES = new ObjectMapper().readTree(Files.readAllBytes(Path.of("tests/fixtures/webhook-signature-fixtures.json")));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String secret() { return FIXTURES.get("secret").asText(); }
  static JsonNode fixture(int i) { return FIXTURES.get("fixtures").get(i); }
  static byte[] body(JsonNode fx) { return fx.get("body").asText().getBytes(StandardCharsets.UTF_8); }

  static Map<String, Object> headers(JsonNode fx) {
    Map<String, Object> h = new HashMap<>();
    fx.get("headers").fields().forEachRemaining(e -> h.put(e.getKey(), e.getValue().asText()));
    return h;
  }

  static Instant at(JsonNode fx, long offsetSeconds) {
    return OffsetDateTime.parse(fx.get("createdAt").asText()).toInstant().plusSeconds(offsetSeconds);
  }

  static String sign(String secret, String body) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
  }

  static String reason(Executable call) {
    WebhookVerificationException e = assertThrows(WebhookVerificationException.class, call::run);
    return e.getReason();
  }

  interface Executable { void run() throws Exception; }

  @TestFactory
  List<DynamicTest> senderSignedFixturesVerify() {
    assertTrue(FIXTURES.get("fixtures").size() > 0);
    List<DynamicTest> tests = new java.util.ArrayList<>();
    for (JsonNode fx : FIXTURES.get("fixtures")) {
      tests.add(DynamicTest.dynamicTest(fx.get("name").asText(), () -> {
        WebhookEvent event = Webhooks.verify(body(fx), headers(fx), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 0));
        assertFalse(event.getEventId().isEmpty());
        assertTrue(event.isKnownEventType(), event.getEventType());
        if (Webhooks.GROUPED_SYNC_EVENT_RESOURCES.containsKey(event.getEventType())) {
          assertNotNull(event.getSyncSummary());
          assertNotNull(event.getSyncSummary().getResult().getResourceUrl());
        } else {
          assertNull(event.getSyncSummary());
        }
        assertNotNull(event.getPayload());
        assertTrue(Webhooks.verifySignature(body(fx), fx.get("headers").get("Finatic-Signature").asText(), secret()));
      }));
    }
    return tests;
  }

  @Test
  void mirroredHeaderAloneAndListValues() throws Exception {
    JsonNode fx = fixture(0);
    String sig = fx.get("headers").get("X-Finatic-Signature").asText();
    Webhooks.verify(body(fx), Map.of("x-finatic-signature", sig), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 0));
    Webhooks.verify(body(fx), Map.of("FINATIC-SIGNATURE", List.of(sig)), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 0));
  }

  @Test
  void rejections() {
    JsonNode fx = fixture(0);
    String sig = fx.get("headers").get("Finatic-Signature").asText();
    Duration tol = Webhooks.DEFAULT_TOLERANCE;
    assertEquals("signature_mismatch", reason(() -> Webhooks.verify((fx.get("body").asText() + " ").getBytes(StandardCharsets.UTF_8), headers(fx), secret(), tol, at(fx, 0))));
    assertEquals("signature_mismatch", reason(() -> Webhooks.verify(body(fx), headers(fx), secret() + "x", tol, at(fx, 0))));
    assertEquals("missing_signature", reason(() -> Webhooks.verify(body(fx), Map.of(), secret(), tol, at(fx, 0))));
    assertEquals("invalid_signature_format", reason(() -> Webhooks.verify(body(fx), Map.of("Finatic-Signature", sig.substring(7)), secret(), tol, at(fx, 0))));
    assertEquals("invalid_signature_format", reason(() -> Webhooks.verify(body(fx), Map.of("Finatic-Signature", "sha256=abcd"), secret(), tol, at(fx, 0))));
    assertEquals("timestamp_outside_tolerance", reason(() -> Webhooks.verify(body(fx), headers(fx), secret(), tol, at(fx, 301))));
    assertEquals("timestamp_outside_tolerance", reason(() -> Webhooks.verify(body(fx), headers(fx), secret(), tol, at(fx, -301))));
    assertThrows(IllegalArgumentException.class, () -> Webhooks.verify(body(fx), headers(fx), ""));
  }

  @Test
  void toleranceWindow() throws Exception {
    JsonNode fx = fixture(0);
    Webhooks.verify(body(fx), headers(fx), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 299));
    Webhooks.verify(body(fx), headers(fx), secret(), Duration.ZERO); // skips the window
    Webhooks.verify(body(fx), headers(fx), secret(), null, Instant.now());
    assertEquals("timestamp_outside_tolerance", reason(() -> Webhooks.verify(body(fx), headers(fx), secret(), Duration.ofSeconds(10), at(fx, 11))));
  }

  @Test
  void unknownEventTypeAccepted() throws Exception {
    String body = "{\"companyAccountId\":\"c\",\"createdAt\":\"2026-12-12T15:04:05Z\",\"environment\":\"live\",\"eventId\":\"evt_1\",\"eventType\":\"account.future.thing\",\"resource\":{\"resourceId\":\"r\",\"resourceType\":\"x\"},\"newField\":1}";
    WebhookEvent event = Webhooks.verify(body.getBytes(StandardCharsets.UTF_8), Map.of("Finatic-Signature", sign("whsec_test", body)), "whsec_test", Duration.ZERO);
    assertFalse(event.isKnownEventType());
    assertEquals("account.future.thing", event.getEventType());
    assertEquals(1, event.getJson().get("newField").asInt());
    assertNull(event.getPayload().getEventType());
  }

  @Test
  void invalidPayloadAndTimestamp() throws Exception {
    Instant now = Instant.parse("2026-12-12T15:04:05Z");
    Map<String, String> cases = Map.of(
        "not json", "invalid_payload",
        "[1,2]", "invalid_payload",
        "{\"eventId\":\"e\"}", "missing_timestamp",
        "{\"createdAt\":\"2026-12-12T15:04:05Z\",\"eventId\":\"e\"}", "invalid_payload");
    for (Map.Entry<String, String> c : cases.entrySet()) {
      String b = c.getKey();
      String sig = sign("whsec_test", b);
      assertEquals(c.getValue(), reason(() -> Webhooks.verify(b.getBytes(StandardCharsets.UTF_8), Map.of("Finatic-Signature", sig), "whsec_test", Webhooks.DEFAULT_TOLERANCE, now)), b);
    }
  }

  @Test
  void groupedSyncOrdersRequireFills() throws Exception {
    String body = "{\"companyAccountId\":\"c\",\"createdAt\":\"2026-12-12T15:04:05Z\",\"environment\":\"live\",\"eventId\":\"evt_1\",\"eventType\":\"account.orders.updated\",\"resource\":{\"accountId\":\"a\",\"grantId\":\"g\",\"resourceId\":\"r\",\"resourceType\":\"orders\"},\"data\":{\"batchId\":\"1c2d3e4f-5a6b-4c7d-8e9f-a0b1c2d3e4f5\",\"origin\":\"poll\",\"completedAt\":\"2026-12-12T15:04:05Z\",\"changeCounts\":{\"created\":1,\"updated\":0,\"deleted\":0,\"unchanged\":0},\"result\":{\"resourceUrl\":\"/x\",\"cursor\":\"c\"}}}";
    String sig = sign("whsec_test", body);
    assertEquals("invalid_payload", reason(() -> Webhooks.verify(body.getBytes(StandardCharsets.UTF_8), Map.of("Finatic-Signature", sig), "whsec_test", Duration.ZERO)));
    JsonNode tx = new ObjectMapper().readTree(body.replace("account.orders.updated", "account.transactions.updated").replace("\"orders\"", "\"transactions\""));
    assertNotNull(Webhooks.decodeGroupedSync(tx));
    assertThrows(IllegalArgumentException.class, () -> Webhooks.decodeGroupedSync(new ObjectMapper().readTree("{\"eventType\":\"order.created\"}")));
  }
}
