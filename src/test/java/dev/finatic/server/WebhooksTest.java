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
    return Instant.ofEpochSecond(fx.get("sentAt").asLong() + offsetSeconds);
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
  List<DynamicTest> sharedCases() {
    assertTrue(FIXTURES.get("cases").size() > 0);
    List<DynamicTest> tests = new java.util.ArrayList<>();
    for (JsonNode c : FIXTURES.get("cases")) {
      tests.add(DynamicTest.dynamicTest(c.get("name").asText(), () -> {
        JsonNode fx = null;
        for (JsonNode f : FIXTURES.get("fixtures")) {
          if (f.get("name").asText().equals(c.get("fixture").asText())) {
            fx = f;
          }
        }
        assertNotNull(fx);
        Map<String, Object> h = new HashMap<>();
        fx.get("headers").fields().forEachRemaining(e -> h.put(e.getKey(), e.getValue().asText()));
        if (c.has("removeHeaders")) {
          c.get("removeHeaders").forEach(n -> h.remove(n.asText()));
        }
        if (c.has("setHeaders")) {
          c.get("setHeaders").fields().forEachRemaining(e -> h.put(e.getKey(), e.getValue().asText()));
        }
        Map<String, Object> sent = new HashMap<>();
        String nameCase = c.has("headerNameCase") ? c.get("headerNameCase").asText() : "";
        h.forEach((k, v) -> sent.put(nameCase.equals("lower") ? k.toLowerCase() : nameCase.equals("upper") ? k.toUpperCase() : k, v));
        String bodyText = fx.get("body").asText() + (c.has("bodySuffix") ? c.get("bodySuffix").asText() : "");
        List<String> secrets = new java.util.ArrayList<>();
        c.get("secrets").forEach(n -> secrets.add(n.asText()));
        Duration tol = Duration.ofSeconds(c.get("tolerance").asLong());
        Instant now = Instant.ofEpochSecond(c.get("now").asLong());
        String expect = c.get("expect").asText();
        if (expect.equals("ok")) {
          WebhookEvent event = Webhooks.verify(bodyText.getBytes(StandardCharsets.UTF_8), sent, secrets, tol, now);
          assertFalse(event.getEventId().isEmpty());
          assertTrue(event.isKnownEventType(), event.getEventType());
          assertNotNull(event.getPayload());
        } else {
          assertEquals(expect, reason(() -> Webhooks.verify(bodyText.getBytes(StandardCharsets.UTF_8), sent, secrets, tol, now)));
        }
      }));
    }
    return tests;
  }

  @Test
  void singleSecretOverloadsAndV1Helper() throws Exception {
    JsonNode fx = fixture(0);
    WebhookEvent event = Webhooks.verify(body(fx), headers(fx), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 0));
    assertFalse(event.getEventId().isEmpty());
    assertTrue(Webhooks.verifySignature(body(fx), fx.get("headers").get("Finatic-Signature").asText(), secret()));
    assertThrows(IllegalArgumentException.class, () -> Webhooks.verify(body(fx), headers(fx), ""));
  }

  @Test
  void mirroredHeaderAloneAndListValues() throws Exception {
    JsonNode fx = fixture(0);
    String sig = fx.get("headers").get("X-Finatic-Signature").asText();
    Webhooks.verify(body(fx), Map.of("x-finatic-signature", sig), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 0));
    Webhooks.verify(body(fx), Map.of("FINATIC-SIGNATURE", List.of(sig)), secret(), Webhooks.DEFAULT_TOLERANCE, at(fx, 0));
  }

  @Test
  void unknownEventTypeAccepted() throws Exception {
    String body = "{\"companyAccountId\":\"c\",\"createdAt\":\"2026-12-12T15:04:05Z\",\"environment\":\"live\",\"eventId\":\"evt_1\",\"eventType\":\"account.future.thing\",\"resource\":{\"resourceId\":\"r\",\"resourceType\":\"x\"},\"newField\":1}";
    WebhookEvent event = Webhooks.verify(body.getBytes(StandardCharsets.UTF_8), Map.of("Finatic-Signature", sign("whsec_test", body)), "whsec_test", Duration.ZERO);
    assertFalse(event.isKnownEventType());
    assertEquals("account.future.thing", event.getEventType());
    assertEquals(1, event.getJson().get("newField").asInt());
    assertEquals(dev.finatic.server.model.FDXWebhookPayload.EventTypeEnum.UNKNOWN_DEFAULT_OPEN_API, event.getPayload().getEventType());
  }

  @Test
  void invalidPayload() throws Exception {
    Instant now = Instant.parse("2026-12-12T15:04:05Z");
    Map<String, String> cases = Map.of(
        "not json", "invalid_payload",
        "[1,2]", "invalid_payload",
        "{\"createdAt\":\"2026-12-12T15:04:05Z\",\"eventId\":\"e\"}", "invalid_payload");
    for (Map.Entry<String, String> c : cases.entrySet()) {
      String b = c.getKey();
      String sig = sign("whsec_test", b);
      assertEquals(c.getValue(), reason(() -> Webhooks.verify(b.getBytes(StandardCharsets.UTF_8), Map.of("Finatic-Signature", sig), "whsec_test", Webhooks.DEFAULT_TOLERANCE, now)), b);
    }
  }
}
