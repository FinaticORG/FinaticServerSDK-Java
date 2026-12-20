package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.finatic.server.model.FDXBrokerOrder;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class FinaticServerTest {
  static final ObjectMapper JSON = new ObjectMapper();
  static final String ACCT = "9b2d1c4e-7f60-4a1b-8c3d-2e5f6a7b8c9d";

  record Req(String method, String path, Map<String, String> query, Headers headers, String body) {}
  record Resp(int status, Object body) {}

  HttpServer server;
  final List<Req> seen = Collections.synchronizedList(new ArrayList<>());
  final Map<String, Function<Req, Resp>> routes = new HashMap<>();

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  static Map<String, Object> envelope(Object data, Object meta) {
    Map<String, Object> success = new LinkedHashMap<>();
    success.put("data", data);
    success.put("meta", meta);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("success", success);
    out.put("error", null);
    out.put("trace_id", "t");
    return out;
  }

  static Map<String, Object> error(String code, String message) {
    return Map.of("error", Map.of("code", code, "message", message), "trace_id", "t");
  }

  static Map<String, String> query(URI uri) {
    Map<String, String> q = new HashMap<>();
    if (uri.getRawQuery() != null) {
      for (String p : uri.getRawQuery().split("&")) {
        String[] kv = p.split("=", 2);
        q.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
      }
    }
    return q;
  }

  FinaticServer start(String apiKey, FinaticServer.Builder... unused) throws IOException {
    return builder(apiKey).build();
  }

  FinaticServer.Builder builder(String apiKey) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", ex -> {
      Req req = new Req(ex.getRequestMethod(), ex.getRequestURI().getPath(), query(ex.getRequestURI()), ex.getRequestHeaders(),
          new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      seen.add(req);
      Function<Req, Resp> route = routes.get(req.method() + " " + req.path());
      Resp resp = route == null ? new Resp(404, Map.of()) : route.apply(req);
      byte[] body = JSON.writeValueAsBytes(resp.body());
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(resp.status(), body.length);
      ex.getResponseBody().write(body);
      ex.close();
    });
    server.start();
    return FinaticServer.builder(apiKey).baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).maxRetries(0);
  }

  void sessionRoutes(String userId) {
    routes.put("POST /api/v1/session/init", r -> String.valueOf(r.headers().getFirst("x-api-key")).matches("key_123|fntc_(sandbox|live)_abc")
        ? new Resp(200, envelope(Map.of("one_time_token", "ott_1", "expires_at", "2026-12-12T12:00:00Z"), null))
        : new Resp(401, error("unauthorized", "bad key")));
    routes.put("POST /api/v1/session/start", r -> {
      if (!"ott_1".equals(r.headers().getFirst("One-Time-Token"))) {
        return new Resp(401, error("unauthorized", "bad token"));
      }
      Map<String, Object> data = new HashMap<>(Map.of("session_id", "sess_1", "company_id", "co_1", "status", "active", "expires_at", "2026-12-12T13:00:00Z"));
      if (userId != null) {
        data.put("user_id", userId);
      }
      return new Resp(200, envelope(data, null));
    });
    routes.put("GET /api/v1/session/portal", r -> "sess_1".equals(r.headers().getFirst("x-session-id"))
        ? new Resp(200, envelope(Map.of("portal_url", "https://connect.finatic.dev/portal/tok?x=1"), null))
        : new Resp(401, error("unauthorized", "no session")));
  }

  @Test
  void environmentIsInferredFromTheKeyPrefix() throws Exception {
    sessionRoutes("user_1");
    builder("fntc_sandbox_abc").build().startSession("user_1");
    assertTrue(seen.size() > 0);
    for (Req r : seen) {
      assertEquals("sandbox", r.headers().getFirst("X-Finatic-Environment"), r.path());
    }
    seen.clear();
    builder("fntc_live_abc").build().startSession("user_1");
    for (Req r : seen) {
      assertEquals("live", r.headers().getFirst("X-Finatic-Environment"), r.path());
    }
    seen.clear();
    builder("fntc_sandbox_abc").environment(Environment.LIVE).build().startSession("user_1");
    for (Req r : seen) {
      assertEquals("live", r.headers().getFirst("X-Finatic-Environment"), r.path());
    }
  }

  @Test
  void perCallEnvironmentOverridesTheClientDefault() throws Exception {
    routes.put("DELETE /api/v1/accounts/" + ACCT + "/orders/o1", r -> new Resp(200, envelope(Map.of(), null)));
    FinaticServer c = builder("fntc_live_abc").build();
    try {
      c.accounts().cancelOrder(java.util.UUID.fromString(ACCT), "o1", "idem-1", null, "sandbox");
    } catch (Exception ignored) {
      // the response shape is not under test; only the request header is
    }
    Req r = seen.stream().filter(x -> x.method().equals("DELETE")).findFirst().orElseThrow();
    assertEquals(List.of("sandbox"), r.headers().get("X-Finatic-Environment"));
    seen.clear();
    try {
      c.accounts().cancelOrder(java.util.UUID.fromString(ACCT), "o1", "idem-2", null, null);
    } catch (Exception ignored) {
      // as above
    }
    r = seen.stream().filter(x -> x.method().equals("DELETE")).findFirst().orElseThrow();
    assertEquals(List.of("live"), r.headers().get("X-Finatic-Environment"));
  }

  @Test
  void resolveEnvironmentPrefersExplicitThenPrefix() {
    assertEquals(Environment.LIVE, Environment.resolve("fntc_sandbox_x", Environment.LIVE));
    assertEquals(Environment.SANDBOX, Environment.resolve("key", Environment.SANDBOX));
    if (System.getenv("FINATIC_API_ENVIRONMENT") == null) {
      assertEquals(Environment.SANDBOX, Environment.resolve("fntc_sandbox_x", null));
      assertEquals(Environment.LIVE, Environment.resolve("fntc_live_x", null));
    }
  }

  @Test
  void startSessionAndHeaders() throws Exception {
    sessionRoutes("user_1");
    FinaticServer c = builder("key_123").environment(Environment.SANDBOX).build();
    Session s = c.startSession("user_1");
    assertEquals("sess_1", s.getSessionId());
    assertTrue(s.isAuthenticated());
    assertEquals("user_1", s.getUserId());
    assertEquals("sess_1", c.getSessionId());
    assertEquals("co_1", c.getCompanyId());
    for (Req r : seen) {
      assertEquals(Version.SDK_HEADER_VALUE, r.headers().getFirst(Version.SDK_HEADER_NAME), r.path());
      assertEquals("sandbox", r.headers().getFirst("X-Finatic-Environment"), r.path());
      assertEquals(Version.SDK_HEADER_VALUE, r.headers().getFirst("User-Agent"), r.path());
    }
  }

  @Test
  void startSessionReturnsTheFullSessionResult() throws Exception {
    sessionRoutes("user_1");
    routes.put("POST /api/v1/session/start", r -> new Resp(200, envelope(Map.of("session_id", "sess_9", "company_id", "co_9",
        "user_id", "user_9", "status", "active", "expires_at", "2026-12-12T13:00:00Z",
        "provided_user_id_rejected", true, "portal_connection_management_pending", true), null)));
    Session s = start("key_123").startSession("user_9");
    assertEquals("sess_9", s.getSessionId());
    assertEquals("co_9", s.getCompanyId());
    assertEquals("user_9", s.getUserId());
    assertEquals(dev.finatic.server.model.SessionStatus.ACTIVE, s.getStatus());
    assertTrue(s.isAuthenticated());
    assertTrue(s.isProvidedUserIdRejected());
    assertTrue(s.isPortalConnectionManagementPending());
    assertEquals("sess_9", s.getRaw().getSessionId());
  }

  @Test
  void apiKeyOnlyOnApiKeyRoutes() throws Exception {
    sessionRoutes(null);
    routes.put("GET /api/v1/sessions/sess_1", r -> new Resp(200, envelope(Map.of(), null)));
    FinaticServer c = start("key_123");
    c.startSession(null);
    c.getPortalUrl(PortalOptions.none());
    c.sessions().getSession("sess_1", null);
    Map<String, String> keyByPath = new HashMap<>();
    for (Req r : seen) {
      keyByPath.put(r.path(), String.valueOf(r.headers().getFirst("x-api-key")));
    }
    assertEquals("key_123", keyByPath.get("/api/v1/session/init"));
    assertEquals("key_123", keyByPath.get("/api/v1/sessions/sess_1"));
    assertEquals("null", keyByPath.get("/api/v1/session/start"));
    assertEquals("null", keyByPath.get("/api/v1/session/portal"));
    assertTrue(FinaticServer.isApiKeyRoute("/api/v1/sessions"));
    assertFalse(FinaticServer.isApiKeyRoute("/api/v1/session/start"));
    assertFalse(FinaticServer.isApiKeyRoute("/health"));
  }

  @Test
  void placeAndModifyOrderSerializeFreeFormFields() throws Exception {
    Map<String, Object> result = Map.of("orderId", "o1", "status", "accepted");
    routes.put("POST /api/v1/accounts/" + ACCT + "/orders", r -> new Resp(200, envelope(result, null)));
    routes.put("PATCH /api/v1/accounts/" + ACCT + "/orders/o1", r -> new Resp(200, envelope(result, null)));
    FinaticServer c = start("k");
    c.setSession("sess_1");
    dev.finatic.server.model.AccountOrderPayload order = new dev.finatic.server.model.AccountOrderPayload()
        .putAdditionalProperty("symbol", "AAPL")
        .putAdditionalProperty("orderType", "limit")
        .putAdditionalProperty("action", "buy")
        .putAdditionalProperty("orderQty", 2)
        .putAdditionalProperty("price", "187.50")
        .putAdditionalProperty("stopPrice", "180")
        .putAdditionalProperty("providerOnlyField", "x1");
    c.accounts().placeOrder(java.util.UUID.fromString(ACCT), "idem-1",
        new dev.finatic.server.model.AccountOrderCommandRequest().order(order), null);
    c.accounts().modifyOrder(java.util.UUID.fromString(ACCT), "o1", "idem-2",
        new dev.finatic.server.model.AccountOrderCommandRequest().order(order), null);
    assertEquals(2, seen.size());
    for (Req r : seen) {
      assertFalse(r.body().isEmpty(), r.method() + " body is empty");
      var sent = JSON.readTree(r.body()).get("order");
      assertNotNull(sent, r.body());
      assertEquals("AAPL", sent.get("symbol").asText());
      assertEquals("limit", sent.get("orderType").asText());
      assertEquals("buy", sent.get("action").asText());
      assertEquals(2, sent.get("orderQty").asInt());
      assertEquals("187.50", sent.get("price").asText());
      assertEquals("180", sent.get("stopPrice").asText());
      assertNull(sent.get("quantity"));
      assertNull(sent.get("limitPrice"));
      assertEquals("x1", sent.get("providerOnlyField").asText());
      assertNull(r.headers().getFirst("x-api-key"));
      assertEquals("sess_1", r.headers().getFirst("x-session-id"));
    }
    assertEquals("idem-1", seen.get(0).headers().getFirst("Idempotency-Key"));
    assertEquals("idem-2", seen.get(1).headers().getFirst("Idempotency-Key"));
  }

  @Test
  void sessionWithoutUserIsNotAuthenticated() throws Exception {
    sessionRoutes(null);
    Session s = start("key_123").startSession(null);
    assertFalse(s.isAuthenticated());
    assertNull(s.getUserId());
    assertFalse(s.isProvidedUserIdRejected());
    assertNotNull(s.getRaw());
    assertFalse(s.toString().contains("sess_1"), "the session id is a credential");
    assertTrue(s.toString().contains("[redacted]"));
  }

  @Test
  void getTokenApiError() throws Exception {
    sessionRoutes(null);
    FinaticApiException e = assertThrows(FinaticApiException.class, () -> start("wrong").getToken());
    assertEquals(401, e.getStatusCode());
    assertEquals("unauthorized", e.getCode());
    assertEquals("t", e.getTraceId());
    assertTrue(e.getMessage().contains("401"));
  }

  @Test
  void envelopeErrorOn200() throws Exception {
    routes.put("POST /api/v1/session/init", r -> new Resp(200, error("rate", "slow down")));
    FinaticApiException e = assertThrows(FinaticApiException.class, () -> start("k").getToken());
    assertEquals("rate", e.getCode());
  }

  @Test
  void portalUrl() throws Exception {
    sessionRoutes(null);
    FinaticServer c = start("key_123");
    assertThrows(IllegalStateException.class, () -> c.getPortalUrl(PortalOptions.none()));
    c.startSession(null);
    String url = c.getPortalUrl(PortalOptions.builder().mode("dark").theme("default").brokers(List.of("alpaca"))
        .kind("broker").assetClasses(List.of("equity", "crypto", "equity")).capabilities(List.of("trading"))
        .stage(List.of("production", "beta")).email("a@b.co").build());
    Map<String, String> q = query(URI.create(url));
    assertEquals("1", q.get("x"));
    assertEquals("dark", q.get("mode"));
    assertEquals("default", q.get("theme"));
    assertEquals("broker", q.get("type"));
    assertEquals("equity,crypto", q.get("asset_classes"));
    assertEquals("trading", q.get("functional_capabilities"));
    assertEquals("production,beta", q.get("stage"));
    assertEquals("a@b.co", q.get("email"));
    assertEquals("[\"alpaca\"]", new String(Base64.getDecoder().decode(q.get("brokers")), StandardCharsets.UTF_8));
    assertEquals("https://connect.finatic.dev/portal/tok?x=1", c.getPortalUrl(null));
  }

  @Test
  void customThemeAndInvalidUrl() {
    String url = PortalOptions.builder().customTheme(Map.of("primary", "#000")).build().apply("https://connect.finatic.dev/p");
    Map<String, String> q = query(URI.create(url));
    assertEquals("custom", q.get("theme"));
    assertEquals("{\"primary\":\"#000\"}", new String(Base64.getDecoder().decode(q.get("themeObject")), StandardCharsets.UTF_8));
    assertThrows(IllegalArgumentException.class, () -> PortalOptions.none().apply("not a url"));
  }

  static Map<String, String> order(String id) {
    return Map.of("orderId", id, "accountId", ACCT, "status", "filled");
  }

  static Map<String, String> fill(String id) {
    return Map.of("fillId", id, "orderId", "ord_1", "securityId", "AAPL", "securityIdType", "ticker",
        "assetType", "equity", "side", "buy", "quantity", "1", "price", "10", "executedAt", "2026-12-12T15:00:00Z");
  }

  @Test
  void iterateOrdersFollowsPageToken() throws Exception {
    List<String> tokens = new ArrayList<>();
    routes.put("GET /api/v1/accounts/" + ACCT + "/orders", r -> {
      String token = r.query().getOrDefault("pageToken", "");
      tokens.add(token);
      if (token.isEmpty()) {
        return new Resp(200, envelope(List.of(order("o1"), order("o2")), Map.of("has_more", true, "next_page_token", "p2")));
      }
      return new Resp(200, envelope(List.of(order("o3")), Map.of("has_more", false)));
    });
    FinaticServer c = start("k");
    c.setSession("sess_1");
    List<String> ids = c.iterateOrders(ACCT, 2).stream().map(FDXBrokerOrder::getOrderId).collect(Collectors.toList());
    assertEquals(List.of("o1", "o2", "o3"), ids);
    assertEquals(List.of("", "p2"), tokens);
    assertEquals("sess_1", seen.get(0).headers().getFirst("x-session-id"));
    assertEquals("2", seen.get(0).query().get("limit"));
  }

  @Test
  void repeatedTokenThrowsInsteadOfLooping() throws Exception {
    routes.put("GET /api/v1/accounts/" + ACCT + "/transactions", r ->
        new Resp(200, envelope(List.of(Map.of("id", "t")), Map.of("has_more", true, "next_page_token", "same"))));
    java.util.Iterator<?> it = start("k").iterateTransactions(ACCT, 0).iterator();
    it.next();
    it.next();
    FinaticApiException e = assertThrows(FinaticApiException.class, it::hasNext);
    assertEquals(Pagination.PAGINATION_STALLED, e.getCode());
    assertEquals(2, seen.size());
  }

  @Test
  void iterateOrderFillsFollowsOffset() throws Exception {
    List<String> offsets = new ArrayList<>();
    routes.put("GET /api/v1/accounts/" + ACCT + "/orders/ord_1/fills", r -> {
      String offset = r.query().getOrDefault("offset", "");
      offsets.add(offset);
      if (offset.isEmpty() || offset.equals("0")) {
        return new Resp(200, envelope(List.of(fill("f1"), fill("f2")), Map.of("has_more", true, "next_offset", 2)));
      }
      return new Resp(200, envelope(List.of(fill("f3")), Map.of("has_more", false)));
    });
    assertEquals(3, start("k").iterateOrderFills(ACCT, "ord_1", 2).stream().count());
    assertEquals("2", offsets.get(1));
  }

  @Test
  void resourcePositionsBalancesAndErrors() throws Exception {
    routes.put("GET /api/v1/accounts/" + ACCT + "/positions", r -> new Resp(403, error("forbidden", "no grant")));
    routes.put("GET /api/v1/accounts/" + ACCT + "/balances", r ->
        new Resp(200, envelope(List.of(Map.of("balanceId", "1"), Map.of("balanceId", "2")), Map.of("has_more", true, "next_page_token", "n"))));
    FinaticServer c = start("k");
    FinaticApiException e = assertThrows(FinaticApiException.class, () -> c.iteratePositions(ACCT, 0).iterator().hasNext());
    assertEquals("forbidden", e.getCode());
    assertEquals("1", c.iterateBalances(ACCT, 0).iterator().next().getBalanceId());
  }

  @Test
  void generatedApisShareTheClient() throws Exception {
    routes.put("GET /api/v1/accounts", r -> new Resp(200, envelope(List.of(Map.of("accountId", "a")), null)));
    FinaticServer c = start("k");
    assertEquals(1, c.accounts().listAccounts(null).getSuccess().getData().size());
    assertEquals(Version.SDK_HEADER_VALUE, seen.get(0).headers().getFirst(Version.SDK_HEADER_NAME));
    assertNotNull(c.accountGrants());
    assertNotNull(c.sessions());
    assertNotNull(c.integrations());
    assertNotNull(c.userLifecycle());
    assertNotNull(c.webhooks());
    assertNotNull(c.session());
    assertNotNull(c.apiClient());
    assertEquals(0, c.httpClient().maxRetries());
  }
}
