// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.finatic.server.api.AccountGrantsApi;
import dev.finatic.server.api.AccountsApi;
import dev.finatic.server.api.IntegrationsApi;
import dev.finatic.server.api.SessionApi;
import dev.finatic.server.api.SessionsApi;
import dev.finatic.server.api.UserLifecycleApi;
import dev.finatic.server.api.WebhooksApi;
import dev.finatic.server.model.FDXBrokerOrder;
import dev.finatic.server.model.FDXBrokerOrderFill;
import dev.finatic.server.model.FDXBrokerOrderFillListEnvelope;
import dev.finatic.server.model.FDXBrokerOrderListEnvelope;
import dev.finatic.server.model.FDXBrokerPosition;
import dev.finatic.server.model.FDXBrokerPositionListEnvelope;
import dev.finatic.server.model.FDXV1Balance;
import dev.finatic.server.model.FDXV1BalanceListEnvelope;
import dev.finatic.server.model.FDXV1Transaction;
import dev.finatic.server.model.FDXV1TransactionListEnvelope;
import dev.finatic.server.model.PortalUrlResponseEnvelope;
import dev.finatic.server.model.SessionResponseData;
import dev.finatic.server.model.SessionResponseDataEnvelope;
import dev.finatic.server.model.SessionStartRequest;
import dev.finatic.server.model.TokenResponseDataEnvelope;
import java.net.http.HttpClient;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Hand-written entry point. Keep it on your backend: it holds the company API key.
 *
 * <p>Generated operations are on {@link #accounts()}, {@link #session()}, etc. They share this
 * client's HTTP stack: the {@code X-Finatic-SDK} header, the retry policy and the current session
 * id ({@code x-session-id}) are added to every request, and the API key ({@code x-api-key}) to the
 * company API-key routes ({@code /api/v1/session/init}, {@code /api/v1/sessions...}) only.
 *
 * <pre>{@code
 * FinaticServer finatic = FinaticServer.builder(System.getenv("FINATIC_API_KEY"))
 *     .environment(Environment.SANDBOX)
 *     .build();
 * String token = finatic.getToken(); // hand to a Client SDK, never the API key
 * }</pre>
 */
public final class FinaticServer {
  /** Finatic production API. */
  public static final String DEFAULT_BASE_URL = "https://api.finatic.dev";

  private final String apiKey;
  private final Environment environment;
  private final ApiClient apiClient;
  private final ObjectMapper mapper;
  private final RetryingHttpClient httpClient;
  private final AccountsApi accounts;
  private final AccountGrantsApi accountGrants;
  private final SessionApi session;
  private final SessionsApi sessions;
  private final IntegrationsApi integrations;
  private final UserLifecycleApi userLifecycle;
  private final WebhooksApi webhooks;

  private volatile String sessionId;
  private volatile String companyId;
  private volatile String userId;

  private FinaticServer(Builder b) {
    this.apiKey = Objects.requireNonNull(b.apiKey, "apiKey");
    this.environment = Environment.resolve(this.apiKey, b.environment);
    int retries = b.maxRetries != null ? b.maxRetries : envRetries();
    HttpClient base = b.httpClient != null ? b.httpClient : HttpClient.newHttpClient();
    this.httpClient = new RetryingHttpClient(base, retries).requestFilter(this::withClientHeaders);
    this.mapper = createObjectMapper();
    String baseUrl = b.baseUrl.endsWith("/") ? b.baseUrl.substring(0, b.baseUrl.length() - 1) : b.baseUrl;
    RetryingHttpClient client = this.httpClient;
    this.apiClient = new ApiClient(HttpClient.newBuilder(), mapper, baseUrl) {
      @Override
      public HttpClient getHttpClient() {
        return client;
      }
    };
    apiClient.setRequestInterceptor(builder -> {
      builder.setHeader("User-Agent", Version.SDK_HEADER_VALUE);
      builder.setHeader(Version.SDK_HEADER_NAME, Version.SDK_HEADER_VALUE);
      String sid = sessionId;
      if (sid != null) {
        builder.setHeader("x-session-id", sid);
      }
    });
    if (b.timeout != null) {
      apiClient.setReadTimeout(b.timeout);
    }
    this.accounts = new AccountsApi(apiClient);
    this.accountGrants = new AccountGrantsApi(apiClient);
    this.session = new SessionApi(apiClient);
    this.sessions = new SessionsApi(apiClient);
    this.integrations = new IntegrationsApi(apiClient);
    this.userLifecycle = new UserLifecycleApi(apiClient);
    this.webhooks = new WebhooksApi(apiClient);
  }

  /**
   * Whether a path is a company API-key route (POST /api/v1/session/init and /api/v1/sessions...).
   * Only those carry {@code x-api-key}; session-scoped calls carry {@code x-session-id} only.
   */
  static boolean isApiKeyRoute(String path) {
    int at = path.indexOf("/api/v1/");
    if (at < 0) {
      return false;
    }
    String rest = path.substring(at + "/api/v1/".length());
    return rest.equals("session/init") || rest.equals("sessions") || rest.startsWith("sessions/");
  }

  /**
   * Adds the client-wide headers the generated request builders cannot see. The environment is a
   * default only: a per-call {@code xFinaticEnvironment} argument (already on the request) wins.
   */
  private java.net.http.HttpRequest withClientHeaders(java.net.http.HttpRequest request) {
    boolean addKey = isApiKeyRoute(request.uri().getPath());
    boolean addEnv = environment != null && request.headers().firstValue("X-Finatic-Environment").isEmpty();
    if (!addKey && !addEnv) {
      return request;
    }
    java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(request, (name, value) -> true);
    if (addKey) {
      b.setHeader("x-api-key", apiKey);
    }
    if (addEnv) {
      b.setHeader("X-Finatic-Environment", environment.value());
    }
    return b.build();
  }

  private static int envRetries() {
    String env = System.getenv("FINATIC_MAX_RETRIES");
    if (env != null && !env.isBlank()) {
      try {
        return Integer.parseInt(env.trim());
      } catch (NumberFormatException ignored) {
        // keep the default
      }
    }
    return RetryPolicy.DEFAULT_MAX_RETRIES;
  }

  /**
   * The generated models' mapper. An enum value newer than this SDK reads as the enum's
   * {@code UNKNOWN_DEFAULT_OPEN_API} constant (never null, never an exception), so the rest of the
   * response still decodes and a comparison such as {@code status == FILLED} cannot misread it.
   */
  public static ObjectMapper createObjectMapper() {
    // Decimals never pass through a binary double (COV15-04): untyped numbers with a fraction (webhook data
    // maps, Object-typed fields, JsonNode trees) read as BigDecimal, and BigDecimal is written as plain digits.
    ObjectMapper mapper = ApiClient.createDefaultObjectMapper()
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
    mapper.setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
    // a native double/float in a request body is written as its shortest round-trip digits (decimal rule, Floats)
    mapper.registerModule(Decimals.module());
    return mapper;
  }

  /** Starts a builder for the company API key. */
  public static Builder builder(String apiKey) {
    return new Builder(apiKey);
  }

  /** Builder. */
  public static final class Builder {
    private final String apiKey;
    private String baseUrl = DEFAULT_BASE_URL;
    private Environment environment;
    private Integer maxRetries;
    private HttpClient httpClient;
    private java.time.Duration timeout;

    private Builder(String apiKey) {
      this.apiKey = apiKey;
    }

    /** Another API host (default https://api.finatic.dev). */
    public Builder baseUrl(String baseUrl) { this.baseUrl = Objects.requireNonNull(baseUrl); return this; }
    /**
     * Sends {@code X-Finatic-Environment} on every request. Optional: defaults to the
     * {@code FINATIC_API_ENVIRONMENT} variable, then the key prefix ({@code fntc_sandbox_} is
     * sandbox), then live.
     */
    public Builder environment(Environment environment) { this.environment = environment; return this; }
    /** Retries after the first attempt (default 3, or FINATIC_MAX_RETRIES; 0 disables). */
    public Builder maxRetries(int maxRetries) { this.maxRetries = maxRetries; return this; }
    /** Your HttpClient; it is wrapped (not replaced) with the SDK header and retry policy. */
    public Builder httpClient(HttpClient httpClient) { this.httpClient = httpClient; return this; }
    /** Per-request read timeout (default: none). */
    public Builder timeout(java.time.Duration timeout) { this.timeout = timeout; return this; }
    public FinaticServer build() { return new FinaticServer(this); }
  }

  /** The environment sent as {@code X-Finatic-Environment}: explicit, then FINATIC_API_ENVIRONMENT, then the key prefix, else live. */
  public Environment environment() { return environment; }

  /** A fresh random key for an order place/modify/cancel call (UUID v4). */
  public static String newIdempotencyKey() { return UUID.randomUUID().toString(); }

  /** The generated API client (base URL, mapper, interceptors). */
  public ApiClient apiClient() { return apiClient; }
  /** Accounts, orders, fills, positions, balances, transactions. */
  public AccountsApi accounts() { return accounts; }
  public AccountGrantsApi accountGrants() { return accountGrants; }
  /** Session bootstrap routes (init/start/portal). Prefer the helpers on this class. */
  public SessionApi session() { return session; }
  /** Company session routes (API key). */
  public SessionsApi sessions() { return sessions; }
  public IntegrationsApi integrations() { return integrations; }
  public UserLifecycleApi userLifecycle() { return userLifecycle; }
  public WebhooksApi webhooks() { return webhooks; }
  /** The HTTP client every generated call goes through. */
  public RetryingHttpClient httpClient() { return httpClient; }

  /** Current session id, null before {@link #startSession(String)}. */
  public String getSessionId() { return sessionId; }
  public String getCompanyId() { return companyId; }
  /** Authenticated user id, null unless the last session was authenticated. */
  public String getUserId() { return userId; }

  /** Reuses a session started elsewhere. */
  public void setSession(String sessionId) {
    this.sessionId = sessionId;
  }

  /**
   * Mints a one-time token (90-second TTL) with the company API key. Hand it to a Client SDK
   * (browser or mobile); never send the API key to a device.
   *
   * @return the one-time token
   * @throws FinaticApiException on an API error
   */
  public String getToken() {
    TokenResponseDataEnvelope resp;
    try {
      resp = session.initSession(null);
    } catch (ApiException e) {
      throw FinaticApiException.fromApiException(e, mapper);
    }
    checkEnvelope(resp.getError(), resp.getTraceId());
    String token = resp.getSuccess() == null || resp.getSuccess().getData() == null
        ? null : resp.getSuccess().getData().getOneTimeToken();
    if (token == null || token.isEmpty()) {
      throw new FinaticApiException(0, null, "init session returned no one_time_token", resp.getTraceId(), null, null);
    }
    return token;
  }

  /**
   * Mints a one-time token and starts a session with it. Pass the portal user id (from Connect
   * onSuccess or an {@code account.grant.created} webhook) for an authenticated session; pass null
   * for a portal-only session (then call {@link #getPortalUrl(PortalOptions)}).
   */
  public Session startSession(String portalUserId) {
    String token = getToken();
    SessionStartRequest body = null;
    if (portalUserId != null && !portalUserId.isEmpty()) {
      body = new SessionStartRequest().userId(portalUserId);
    }
    SessionResponseDataEnvelope resp;
    try {
      resp = session.startSession(token, null, body);
    } catch (ApiException e) {
      throw FinaticApiException.fromApiException(e, mapper);
    }
    checkEnvelope(resp.getError(), resp.getTraceId());
    SessionResponseData data = resp.getSuccess() == null ? null : resp.getSuccess().getData();
    if (data == null || data.getSessionId() == null || data.getSessionId().isEmpty()) {
      throw new FinaticApiException(0, null, "start session returned no session_id", resp.getTraceId(), null, null);
    }
    Session s = new Session(data);
    this.sessionId = s.getSessionId();
    this.companyId = s.getCompanyId();
    this.userId = s.getUserId();
    return s;
  }

  /**
   * The hosted Connect URL for the current session. Redirect the user to it; treat the full URL as
   * a secret.
   *
   * @throws IllegalStateException before a session is started
   */
  public String getPortalUrl(PortalOptions options) {
    String sid = sessionId;
    if (sid == null || sid.isEmpty()) {
      throw new IllegalStateException("finatic: session not started; call startSession first");
    }
    PortalUrlResponseEnvelope resp;
    try {
      resp = session.getPortalUrl(sid, null);
    } catch (ApiException e) {
      throw FinaticApiException.fromApiException(e, mapper);
    }
    checkEnvelope(resp.getError(), resp.getTraceId());
    String url = resp.getSuccess() == null || resp.getSuccess().getData() == null
        ? null : resp.getSuccess().getData().getPortalUrl();
    if (url == null || url.isEmpty()) {
      throw new FinaticApiException(0, null, "invalid portal URL response: missing portal_url", resp.getTraceId(), null, null);
    }
    return (options == null ? PortalOptions.none() : options).apply(url);
  }

  /**
   * Realtime stream of events for the current session (beta). Needs a started session; the
   * one-time ticket is fetched on every connect.
   */
  public RealtimeClient realtime() {
    if (sessionId == null || sessionId.isEmpty()) {
      throw new IllegalStateException("finatic: session not started; call startSession first");
    }
    dev.finatic.server.api.RealtimeApi api = new dev.finatic.server.api.RealtimeApi(apiClient);
    return new RealtimeClient(() -> {
      dev.finatic.server.model.RealtimeTicketResponseEnvelope r = call(() -> api.createRealtimeTicket(null, null));
      checkEnvelope(r.getError(), r.getTraceId());
      var data = r.getSuccess() == null ? null : r.getSuccess().getData();
      if (data == null || data.getTicket() == null || data.getUrl() == null) {
        throw new FinaticApiException(0, null, "realtime ticket response is missing ticket or url", r.getTraceId(), null, null);
      }
      return new RealtimeClient.Ticket(data.getTicket(), data.getUrl());
    });
  }

  private static void checkEnvelope(Map<String, Object> error, String traceId) {
    if (error != null) {
      throw FinaticApiException.fromEnvelope(error, traceId, 0);
    }
  }

  private interface Call<T> {
    T run() throws ApiException;
  }

  private <T> T call(Call<T> call) {
    try {
      return call.run();
    } catch (ApiException e) {
      throw FinaticApiException.fromApiException(e, mapper);
    }
  }

  private static Integer limitOf(int limit) {
    return limit > 0 ? limit : null;
  }

  /**
   * Every order of an account (keyset pagination). {@code limit <= 0} uses the API page size.
   *
   * <pre>{@code
   * for (FDXBrokerOrder order : finatic.iterateOrders(accountId, 0)) { ... }
   * }</pre>
   */
  public Pagination.Paged<FDXBrokerOrder> iterateOrders(String accountId, int limit) {
    UUID id = UUID.fromString(accountId);
    return Pagination.byPageToken(token -> {
      FDXBrokerOrderListEnvelope r = call(() -> accounts.listOrders(id, limitOf(limit), null, null, null, token, null, null));
      checkEnvelope(r.getError(), r.getTraceId());
      return r.getSuccess() == null ? new Pagination.Page<>(null, null)
          : Pagination.Page.of(r.getSuccess().getData(), r.getSuccess().getMeta());
    });
  }

  /** Every position of an account. */
  public Pagination.Paged<FDXBrokerPosition> iteratePositions(String accountId, int limit) {
    UUID id = UUID.fromString(accountId);
    return Pagination.byPageToken(token -> {
      FDXBrokerPositionListEnvelope r = call(() -> accounts.listPositions(id, limitOf(limit), null, token, null));
      checkEnvelope(r.getError(), r.getTraceId());
      return r.getSuccess() == null ? new Pagination.Page<>(null, null)
          : Pagination.Page.of(r.getSuccess().getData(), r.getSuccess().getMeta());
    });
  }

  /** Every balance row of an account. */
  public Pagination.Paged<FDXV1Balance> iterateBalances(String accountId, int limit) {
    UUID id = UUID.fromString(accountId);
    return Pagination.byPageToken(token -> {
      FDXV1BalanceListEnvelope r = call(() -> accounts.listBalances(id, limitOf(limit), null, token, null));
      checkEnvelope(r.getError(), r.getTraceId());
      return r.getSuccess() == null ? new Pagination.Page<>(null, null)
          : Pagination.Page.of(r.getSuccess().getData(), r.getSuccess().getMeta());
    });
  }

  /** Every transaction of an account. */
  public Pagination.Paged<FDXV1Transaction> iterateTransactions(String accountId, int limit) {
    UUID id = UUID.fromString(accountId);
    return Pagination.byPageToken(token -> {
      FDXV1TransactionListEnvelope r = call(() -> accounts.listTransactions(id, limitOf(limit), null, null, null, token, null));
      checkEnvelope(r.getError(), r.getTraceId());
      return r.getSuccess() == null ? new Pagination.Page<>(null, null)
          : Pagination.Page.of(r.getSuccess().getData(), r.getSuccess().getMeta());
    });
  }

  /** Every fill of an order (offset pagination, {@code limit <= 1000}). */
  public Pagination.Paged<FDXBrokerOrderFill> iterateOrderFills(String accountId, String orderId, int limit) {
    UUID id = UUID.fromString(accountId);
    return Pagination.byOffset(offset -> {
      FDXBrokerOrderFillListEnvelope r = call(() -> accounts.listOrderFills(id, orderId, limitOf(limit), offset > 0 ? offset : null, null));
      checkEnvelope(r.getError(), r.getTraceId());
      return r.getSuccess() == null ? new Pagination.Page<>(null, null)
          : Pagination.Page.of(r.getSuccess().getData(), r.getSuccess().getMeta());
    });
  }
}
