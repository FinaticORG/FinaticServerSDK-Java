package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The decimal rule (COV15-04, vectors: conformance/decimal.json): every parse vector runs through the
 * SDK's real decoders (REST model, webhook event data, realtime event) and every serialize vector through
 * the request-body mapper. No value may pass through a binary double.
 */
class DecimalConformanceTest {
  static final ObjectMapper MAPPER = FinaticServer.createObjectMapper();
  static final String SECRET = "whsec_test";

  static Stream<JsonNode> parseCases() { return ConformanceTest.cases("decimal.json", "parse"); }

  static Stream<JsonNode> serializeCases() { return ConformanceTest.cases("decimal.json", "serialize"); }

  /** name -> expected decimal string for each (path, value) the case checks. */
  static Map<List<Object>, String> expectations(JsonNode c) {
    Map<List<Object>, String> out = new java.util.LinkedHashMap<>();
    if (c.has("fields")) {
      c.get("fields").fields().forEachRemaining(e -> out.put(List.of(e.getKey()), e.getValue().asText()));
    } else if (c.has("path")) {
      List<Object> p = new ArrayList<>();
      c.get("path").forEach(n -> p.add(n.isInt() ? (Object) n.asInt() : n.asText()));
      out.put(p, c.get("expect").asText());
    } else {
      out.put(List.of(c.get("field").asText()), c.get("expect").asText());
    }
    return out;
  }

  static Object walk(Object root, List<Object> path) {
    Object cur = root;
    for (Object step : path) {
      cur = step instanceof Integer i ? ((List<?>) cur).get(i) : ((Map<?, ?>) cur).get(step);
    }
    return cur;
  }

  static void assertDecimal(String expect, Object actual, String name) {
    assertNotNull(actual, name);
    assertFalse(actual instanceof Double || actual instanceof Float, name + ": went through a binary float");
    BigDecimal got = actual instanceof BigDecimal b ? b : new BigDecimal(actual.toString());
    assertEquals(0, new BigDecimal(expect).compareTo(got), name + ": " + got + " != " + expect);
  }

  @ParameterizedTest
  @MethodSource("parseCases")
  void webhookEventData(JsonNode c) throws Exception {
    String name = c.get("name").asText();
    String body = "{\"accountId\":\"a1\",\"companyAccountId\":\"c1\",\"createdAt\":\"2026-12-12T15:04:05Z\","
        + "\"data\":" + c.get("json").asText() + ",\"environment\":\"live\",\"eventId\":\"e1\","
        + "\"eventType\":\"account.position.updated\",\"grantId\":\"g1\","
        + "\"resource\":{\"accountId\":\"a1\",\"grantId\":\"g1\",\"resourceId\":\"r1\",\"resourceType\":\"positions\"},"
        + "\"schemaVersion\":\"v1\"}";
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    String sig = "sha256=" + java.util.HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    WebhookEvent event = Webhooks.verify(body.getBytes(StandardCharsets.UTF_8),
        Map.of("Finatic-Signature", sig), SECRET, Duration.ZERO);
    expectations(c).forEach((path, expect) -> assertDecimal(expect, walk(event.getData(), path), name));
  }

  @ParameterizedTest
  @MethodSource("parseCases")
  void realtimeEvent(JsonNode c) {
    String name = c.get("name").asText();
    List<RealtimeClient.Message> got = new ArrayList<>();
    RealtimeClient client = new RealtimeClient(() -> new RealtimeClient.Ticket("t", "wss://rt.example/ws"),
        (url, l) -> new RealtimeClientTest.FakeSocket(url, l) {
          { socketRef[0] = this; }
        }, new RealtimeClientTest.FakeTimers(), Runnable::run, () -> 0.5, () -> 0L);
    client.subscribe(got::add);
    RealtimeClientTest.FakeSocket socket = socketRef[0];
    socket.frame("{\"type\":\"ready\"}");
    String event = c.get("json").asText();
    socket.frame("{\"type\":\"event\",\"sequence\":1,\"subscriptionId\":\"s1\",\"event\":{\"eventId\":\"e1\","
        + event.substring(1) + "}");
    assertEquals(1, got.size(), name);
    expectations(c).forEach((path, expect) -> assertDecimal(expect, walk(got.get(0).event(), path), name));
  }

  static final RealtimeClientTest.FakeSocket[] socketRef = new RealtimeClientTest.FakeSocket[1];

  @ParameterizedTest
  @MethodSource("parseCases")
  void restModelFields(JsonNode c) throws Exception {
    String name = c.get("name").asText();
    // Typed REST models: FDXOrderLeg carries quantity/limitPrice/stopPrice, OpenPosition price,
    // FDXBrokerOrder commission; fields with no typed model are covered by the untyped decoders above.
    Map<String, Class<?>> models = Map.of(
        "quantity", dev.finatic.server.model.FDXOrderLeg.class,
        "limitPrice", dev.finatic.server.model.FDXOrderLeg.class,
        "stopPrice", dev.finatic.server.model.FDXOrderLeg.class,
        "price", dev.finatic.server.model.OpenPosition.class,
        "commission", dev.finatic.server.model.FDXBrokerOrder.class);
    Map<List<Object>, String> exp = expectations(c);
    List<Object> first = exp.keySet().iterator().next();
    if (first.size() != 1 || !models.containsKey(first.get(0))) {
      return;
    }
    for (Map.Entry<List<Object>, String> e : exp.entrySet()) {
      String field = (String) e.getKey().get(0);
      Object model = MAPPER.readValue(c.get("json").asText(), models.get(field));
      Object value = model.getClass().getMethod("get" + Character.toUpperCase(field.charAt(0)) + field.substring(1))
          .invoke(model);
      assertDecimal(e.getValue(), value, name);
    }
  }

  @ParameterizedTest
  @MethodSource("serializeCases")
  void orderBodyWritesExactDigits(JsonNode c) throws Exception {
    String name = c.get("name").asText();
    BigDecimal value = new BigDecimal(c.get("value").asText());
    dev.finatic.server.model.FDXOrderLeg leg = new dev.finatic.server.model.FDXOrderLeg();
    leg.setQuantity(value);
    leg.setLimitPrice(value);
    String wire = MAPPER.writeValueAsString(leg);
    String want = c.get("expect_wire_number").asText();
    assertTrue(wire.contains("\"quantity\":" + want), name + ": " + wire);
    assertTrue(wire.contains("\"limitPrice\":" + want), name + ": " + wire);
    JsonNode back = MAPPER.readTree(wire);
    assertEquals(0, value.compareTo(back.get("quantity").decimalValue()), name);
  }

  static Stream<JsonNode> floatCases() { return ConformanceTest.cases("decimal.json", "serialize_float"); }

  @ParameterizedTest
  @MethodSource("floatCases")
  void nativeDoubleIsWrittenAsShortestDigits(JsonNode c) throws Exception {
    String name = c.get("name").asText();
    double d = Double.parseDouble(c.get("double").asText());
    String want = c.get("expect_wire_number").asText();
    // typed model via the helper
    dev.finatic.server.model.FDXOrderLeg leg = new dev.finatic.server.model.FDXOrderLeg();
    leg.setQuantity(Decimals.of(d));
    leg.setLimitPrice(Decimals.of(d));
    String wire = MAPPER.writeValueAsString(leg);
    assertTrue(wire.contains("\"quantity\":" + want + ",") || wire.contains("\"quantity\":" + want + "}"), name + ": " + wire);
    // untyped body: a raw Double
    String raw = MAPPER.writeValueAsString(Map.of("price", d));
    assertEquals("{\"price\":" + want + "}", raw, name);
  }

  @Test
  void nonFiniteDoublesAreRejected() {
    for (JsonNode n : (Iterable<JsonNode>) () -> ConformanceTest.load("decimal.json").get("serialize_float_reject").iterator()) {
      double d = Double.parseDouble(n.asText());
      assertThrows(IllegalArgumentException.class, () -> Decimals.of(d), n.asText());
      assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
          () -> MAPPER.writeValueAsString(Map.of("price", d)), n.asText());
    }
  }

  @Test
  void floatHelperNeverUsesTheBinaryExpansion() {
    assertEquals("0.1", Decimals.of(0.1).toPlainString());
    assertEquals("0.1", Decimals.of(0.1f).toPlainString());
    assertEquals("187.25", Decimals.of("187.25").toPlainString());
  }

  @Test
  void vectorsAreLoaded() {
    assertTrue(floatCases().count() >= 10);
    assertTrue(parseCases().count() >= 12);
    assertTrue(serializeCases().count() >= 4);
  }
}
