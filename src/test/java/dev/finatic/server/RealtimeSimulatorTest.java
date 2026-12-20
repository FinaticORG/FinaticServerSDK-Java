package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The real {@link RealtimeClient} (JDK WebSocket) against the shared protocol simulator.
 *
 * <p>Scenarios live in src/test/resources/conformance/realtime-sim.json and the simulator in
 * realtime_sim.py (python3 only); both are byte-identical copies from FinaticORG/.github
 * {@code sdk-conformance/} (spec: realtime-protocol.md). A failure here is a behaviour difference
 * from the other SDKs' realtime clients: fix the client, never loosen the scenario.
 */
class RealtimeSimulatorTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Path DIR = Path.of("src", "test", "resources", "conformance");
  private static final long WAIT_MS = 8_000;
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static Process sim;
  private static int port;

  @BeforeAll
  static void startSimulator() throws IOException {
    sim = new ProcessBuilder("python3", DIR.resolve("realtime_sim.py").toString(), "--exit-on-stdin-close")
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start();
    BufferedReader out = new BufferedReader(new InputStreamReader(sim.getInputStream(), StandardCharsets.UTF_8));
    port = JSON.readTree(out.readLine()).get("port").asInt();
  }

  @AfterAll
  static void stopSimulator() throws Exception {
    if (sim != null) {
      sim.getOutputStream().close();
      if (!sim.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
        sim.destroyForcibly();
      }
    }
  }

  @TestFactory
  Stream<DynamicTest> scenarios() throws IOException {
    JsonNode scenarios = JSON.readTree(DIR.resolve("realtime-sim.json").toFile()).get("scenarios");
    assertTrue(scenarios.size() > 0);
    List<DynamicTest> tests = new ArrayList<>();
    for (JsonNode scenario : scenarios) {
      tests.add(DynamicTest.dynamicTest(scenario.get("id").asText(), () -> run(scenario)));
    }
    return tests.stream();
  }

  private static String base(String id) {
    return "http://127.0.0.1:" + port + "/scenarios/" + id;
  }

  private static HttpResponse<String> http(String method, String url) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
    b = method.equals("POST") ? b.POST(HttpRequest.BodyPublishers.noBody()) : b.GET();
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode report(String id) throws Exception {
    return JSON.readTree(http("GET", base(id) + "/report").body());
  }

  private static void until(BooleanSupplier predicate, Supplier<String> what) throws Exception {
    long deadline = System.currentTimeMillis() + WAIT_MS;
    while (!predicate.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) {
        fail("timed out waiting for " + what.get());
      }
      Thread.sleep(10);
    }
  }

  private static boolean subsequence(List<String> wanted, List<String> seen) {
    Iterator<String> it = seen.iterator();
    for (String w : wanted) {
      boolean found = false;
      while (it.hasNext()) {
        if (it.next().equals(w)) {
          found = true;
          break;
        }
      }
      if (!found) {
        return false;
      }
    }
    return true;
  }

  private static List<String> strings(JsonNode array) {
    if (array == null || array.isNull()) {
      return null;
    }
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.asText()));
    return out;
  }

  private static void run(JsonNode scenario) throws Exception {
    String id = scenario.get("id").asText();
    String base = base(id);
    List<String> delivered = new CopyOnWriteArrayList<>();
    List<String> statuses = new CopyOnWriteArrayList<>();
    List<RealtimeClient.RealtimeError> errors = new CopyOnWriteArrayList<>();
    List<RealtimeClient.ResumeGap> gaps = new CopyOnWriteArrayList<>();
    Map<String, RealtimeClient.Subscription> subs = new LinkedHashMap<>();

    RealtimeClient client = new RealtimeClient(() -> {
      HttpResponse<String> response;
      try {
        response = http("POST", base + "/ticket");
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      if (response.statusCode() != 200) {
        throw new FinaticApiException(response.statusCode(), null,
            "ticket request failed (" + response.statusCode() + ")", null, null, null);
      }
      try {
        JsonNode body = JSON.readTree(response.body());
        return new RealtimeClient.Ticket(body.get("ticket").asText(), body.get("url").asText());
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    });
    client.onStatusChange((s, e) -> statuses.add(s.name().toLowerCase()));
    client.onError(errors::add);
    client.onResumeGap(gaps::add);
    try {
      for (JsonNode step : scenario.get("client").get("steps")) {
        String kind = step.fieldNames().next();
        JsonNode arg = step.get(kind);
        switch (kind) {
          case "subscribe" -> {
            int count = arg.path("count").asInt(1);
            for (int i = 0; i < count; i++) {
              RealtimeClient.Subscription sub = client.subscribe(strings(arg.get("events")),
                  strings(arg.get("accounts")),
                  m -> delivered.add(m.subscriptionId() + ":" + m.event().get("eventId")));
              subs.put(sub.id(), sub);
            }
          }
          case "unsubscribe" -> subs.get(arg.asText()).unsubscribe();
          case "sleep_ms" -> Thread.sleep(arg.asLong());
          case "await" -> {
            String what = arg.fieldNames().next();
            JsonNode value = arg.get(what);
            BooleanSupplier check = switch (what) {
              case "status" -> () -> client.status().name().toLowerCase().equals(value.asText());
              case "delivered" -> () -> delivered.size() >= value.asInt();
              case "gaps" -> () -> gaps.size() >= value.asInt();
              case "errors" -> () -> errors.size() >= value.asInt();
              case "sockets_opened" -> () -> {
                try {
                  return report(id).get("sockets_opened").asInt() >= value.asInt();
                } catch (Exception e) {
                  return false;
                }
              };
              case "sim_done" -> () -> {
                try {
                  return report(id).get("done").asBoolean();
                } catch (Exception e) {
                  return false;
                }
              };
              default -> throw new AssertionError("unknown await " + what);
            };
            until(check, () -> what + "=" + value + " (statuses " + statuses + ", delivered " + delivered.size()
                + ", errors " + errors.size() + ", gaps " + gaps.size() + ")");
          }
          default -> throw new AssertionError("unknown client step " + step);
        }
      }

      Thread.sleep(50);
      JsonNode simReport = report(id);
      JsonNode expect = scenario.get("expect");
      assertEquals(0, simReport.get("violations").size(), () -> "violations: " + simReport.get("violations"));
      assertTrue(simReport.get("done").asBoolean(), () -> "simulator not done: " + simReport);
      if (expect.has("delivered")) {
        assertEquals(strings(expect.get("delivered")), new ArrayList<>(delivered));
      }
      if (expect.has("delivered_count")) {
        assertEquals(expect.get("delivered_count").asInt(), delivered.size());
      }
      if (expect.has("delivered_last")) {
        List<String> want = strings(expect.get("delivered_last"));
        assertTrue(delivered.size() >= want.size(), () -> "delivered " + delivered);
        assertEquals(want, new ArrayList<>(delivered.subList(delivered.size() - want.size(), delivered.size())));
      }
      if (expect.has("final_status")) {
        assertEquals(expect.get("final_status").asText(), client.status().name().toLowerCase());
      }
      if (expect.has("error")) {
        assertNotNull(client.error());
        assertEquals(expect.get("error").get("code").asText(), client.error().getCode());
      }
      if (expect.has("errors")) {
        JsonNode want = expect.get("errors");
        assertEquals(want.size(), errors.size(), () -> "errors " + errors);
        for (int i = 0; i < want.size(); i++) {
          if (want.get(i).has("code")) {
            assertEquals(want.get(i).get("code").asText(), errors.get(i).getCode());
          }
          if (want.get(i).has("subscriptionId")) {
            assertEquals(want.get(i).get("subscriptionId").asText(), errors.get(i).getSubscriptionId());
          }
        }
      }
      if (expect.has("gaps")) {
        JsonNode want = expect.get("gaps");
        assertEquals(want.size(), gaps.size());
        for (int i = 0; i < want.size(); i++) {
          RealtimeClient.ResumeGap g = gaps.get(i);
          JsonNode w = want.get(i);
          assertEquals(w.get("action").asText(), g.action());
          assertEquals(w.get("fromSequence").asLong(), g.fromSequence());
          assertEquals(w.get("latestSequence").asLong(), g.latestSequence());
          if (w.get("earliestSequence").isNull()) {
            assertNull(g.earliestSequence());
          } else {
            assertEquals(w.get("earliestSequence").asLong(), g.earliestSequence());
          }
        }
      }
      if (expect.has("statuses_in_order")) {
        assertTrue(subsequence(strings(expect.get("statuses_in_order")), statuses), () -> "statuses " + statuses);
      }
      JsonNode ceilings = expect.path("max_reconnect_delay_ms");
      JsonNode delays = simReport.get("reconnect_delays_ms");
      for (int i = 0; i < Math.min(ceilings.size(), delays.size()); i++) {
        if (!ceilings.get(i).isNull()) {
          assertTrue(delays.get(i).asDouble() <= ceilings.get(i).asDouble(), () -> "reconnect delays " + delays);
        }
      }
      Iterator<Map.Entry<String, JsonNode>> fields = expect.path("sim").fields();
      while (fields.hasNext()) {
        Map.Entry<String, JsonNode> f = fields.next();
        assertEquals(f.getValue(), simReport.get(f.getKey()), () -> f.getKey() + " in " + simReport);
      }
    } finally {
      client.close();
    }
  }
}
