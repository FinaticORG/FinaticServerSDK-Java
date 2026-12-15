# Finatic Server SDK (Java)

Java SDK for embedding Finatic in **your backend**. Keep the company API key on
the server. Mint a 90-second one-time token for a Client SDK (browser or
mobile), or start a session and redirect to Connect.

## Install

Maven:

```xml
<dependency>
  <groupId>dev.finatic</groupId>
  <artifactId>finatic-server</artifactId>
  <version>0.1.0</version>
</dependency>
```

Gradle: `implementation("dev.finatic:finatic-server:0.1.0")`

Requires Java 17 or newer. Uses `java.net.http` and Jackson; no other runtime
dependencies.

## Quick start

```java
import dev.finatic.server.*;

FinaticServer finatic = FinaticServer.builder(System.getenv("FINATIC_API_KEY"))
    .environment(Environment.SANDBOX)
    .build();

// Client SDK (browser/mobile): 90-second token. Never send the API key to a device.
String token = finatic.getToken();

// Redirect flow: start a session first (getPortalUrl requires it).
finatic.startSession(null);
String portalUrl = finatic.getPortalUrl(PortalOptions.builder().mode("dark").build());

// After account.grant.created, start a session for that portal user, then read.
Session session = finatic.startSession("user-from-connect-onSuccess");
if (!session.isAuthenticated()) {
  throw new IllegalStateException("session is " + session.getStatus());
}
var accounts = finatic.accounts().listAccounts(null).getSuccess().getData();
for (FDXBrokerPosition position : finatic.iteratePositions(accountId, 0)) {
  // ...
}
```

Runnable versions: [`examples/`](examples/src/main/java/dev/finatic/examples)
(`Quickstart`, `WebhookReceiver`, and the `Smoke` test CI runs against a mock).

`Environment.SANDBOX` selects Finatic synthetic data (`fntc_sandbox_` keys). When you do not set
an environment, the client infers it: `FINATIC_API_ENVIRONMENT` if set, otherwise sandbox for
`fntc_sandbox_` keys and live for everything else. An explicit `.environment(...)` always wins.
Broker paper/sim accounts stay `LIVE`.

## Auth model

| Credential | Where it lives | Used for |
|------------|----------------|----------|
| Company API key (`x-api-key`) | Your backend only | `getToken`, `startSession`, company session routes |
| One-time token | Handed to a Client SDK, 90-second TTL | `POST /api/v1/session/start` |
| Session id (`x-session-id`) | Held by the client after `startSession` | Account-scoped reads and orders |

`startSession` returns a `Session` (`getSessionId()`, `getCompanyId()`,
`getUserId()`, `getStatus()`, ...) and reports `isAuthenticated()` separately
from success: account
reads need an `active` session that carries the server-authoritative user id.
`Session` also exposes `getStatus()`, `isProvidedUserIdRejected()` and
`isPortalConnectionManagementPending()`.

Every generated operation is available on the client (`finatic.accounts()`,
`finatic.accountGrants()`, `finatic.sessions()`, `finatic.webhooks()`, ...).
They share the client's HTTP stack, so the current session id, environment
header, SDK header and retry policy apply to them too. The API key is sent
only to the company API-key routes (`/api/v1/session/init`,
`/api/v1/sessions...`); session-scoped calls carry `x-session-id` alone. Order
commands take an `Idempotency-Key`; set one so the call is safe to retry:

```java
AccountOrderPayload order = new AccountOrderPayload()
    .putAdditionalProperty("symbol", "AAPL")
    .putAdditionalProperty("orderType", "market")
    .putAdditionalProperty("quantity", 1)
    .putAdditionalProperty("side", "buy"); // provider-specific fields pass through as-is
finatic.accounts().placeOrder(UUID.fromString(accountId), "partner-order-123",
    new AccountOrderCommandRequest().order(order), null);
```

The body goes out as `{"order": {...}}`.

## Embed Connect

Connect is the hosted flow at `finatic.dev/connect`. `getPortalUrl` returns the
URL for the current session; `PortalOptions` sets `theme`/`customTheme`,
`brokers`, `kind` (`broker`/`exchange`), `assetClasses`, `capabilities`,
`stage`, `email` and `mode`. Treat the full URL as secret. Wait for the
`account.grant.created` webhook (or poll accounts on an active session) before
account-scoped reads.

## Verify webhook deliveries

Every delivery carries `Finatic-Signature: sha256=<hex>` (also sent as
`X-Finatic-Signature`): HMAC-SHA256 of the exact raw request body, keyed with
your endpoint's signing secret as given (its UTF-8 bytes; do not hex-decode
it). `Webhooks.verify` checks it in constant time, checks the signed
`createdAt` against a replay window (default 300 seconds), and returns the
decoded event:

```java
byte[] body = request.getInputStream().readAllBytes(); // raw bytes, before any JSON parsing
try {
  WebhookEvent event = Webhooks.verify(body, headers, System.getenv("FINATIC_WEBHOOK_SECRET"));
  if (alreadyProcessed(event.getEventId())) {
    return;
  }
  System.out.println(event.getEventType() + " " + event.getEventId());
} catch (WebhookVerificationException e) {
  response.sendError(400, e.getReason()); // e.g. signature_mismatch
}
```

- `headers` is any `Map<String, ?>` (values a `String` or a list of them);
  names match case-insensitively, so `HttpHeaders.map()`, a servlet header map
  or `com.sun.net.httpserver.Headers` all work.
- Pass the raw body bytes, never a re-encoded object: re-serializing cannot
  reproduce the signed bytes.
- **Deduplicate on `eventId`.** Delivery is at-least-once: retries and
  redeliveries send the same `eventId` and `createdAt`.
- **Replay window.** The `Finatic-Timestamp` header is not signed, so the
  window is measured from the signed body's `createdAt`. Pass `Duration.ZERO`
  as the tolerance for a manual redelivery of an old event and rely on
  `eventId` deduplication.
- Failure reasons (`getReason()`) are stable: `missing_signature`,
  `invalid_signature_format`, `signature_mismatch`, `invalid_payload`,
  `missing_timestamp`, `timestamp_outside_tolerance`.
- An `eventType` newer than this SDK is accepted (`isKnownEventType()` is
  then false; `getJson()` keeps every field). Grouped-sync events
  (`account.orders.updated`, `account.transactions.updated`) carry the decoded
  `FDXSyncSummaryData` in `getSyncSummary()`; `Webhooks.decodeGroupedSync`
  decodes an already-parsed body.

The tests verify deliveries signed by the Finatic webhook sender
(`tests/fixtures/webhook-signature-fixtures.json`, shared with the Python and
Node SDKs).

## Errors and retries

Helper methods throw `FinaticApiException` (unchecked: `getStatusCode()`,
`getCode()`, `getTraceId()`, `getDetails()`) for API error envelopes and
non-2xx responses. Generated operations throw the checked `ApiException` with
the raw body.

Requests are retried on 429/502/503/504 and connection errors: GET/HEAD/OPTIONS
always, writes only when they carry an `Idempotency-Key`. Writes without one
are never retried. Backoff is exponential with full jitter (0.5 s base, 8 s
cap) and `Retry-After` is honored up to 60 seconds; a longer `Retry-After`
returns the response. Configure with `.maxRetries(n)` or `FINATIC_MAX_RETRIES`
(default 3; `0` disables). `.httpClient(...)` wraps your `HttpClient` rather
than replacing it.

## Pagination

```java
for (FDXBrokerOrder order : finatic.iterateOrders(accountId, 0)) {
  System.out.println(order.getOrderId());
}
long fills = finatic.iterateOrderFills(accountId, orderId, 500).stream().count();
```

`iterateOrders`, `iteratePositions`, `iterateBalances`, `iterateTransactions`
and `iterateAccountResource` follow `meta.next_page_token`;
`iterateOrderFills` follows `meta.next_offset`. Pages are fetched lazily;
iteration stops on a repeated token or a non-advancing offset. API errors
surface as `FinaticApiException` during iteration.

## SDK identification

Each request sends `X-Finatic-SDK: finatic-server-java/<version>` so Finatic
can tell which SDK versions are in use. It carries no user data.

## Package layout

| Path | Role |
|------|------|
| `dev.finatic.server.FinaticServer`, `Session`, `PortalOptions`, `Pagination`, `RetryingHttpClient`, `RetryPolicy`, `Webhooks`, `WebhookEvent`, `Version` | Hand-written client, retries, iterators, webhook verification |
| `dev.finatic.server.api`, `dev.finatic.server.model`, `ApiClient`, ... | Generated from the FinaticAPI OpenAPI contract (openapi-generator 7.18.0, `native` library) |
| `spec/` | Pinned FinaticAPI artifact (+ sha256 provenance) and the curated server spec |
| `scripts/` | `generate.sh`, `check_drift.sh`, `pull_spec.sh`, release helpers |

## Common commands

| Task | Command |
|------|---------|
| Test (+ coverage gate) | `mvn verify` |
| Regenerate | `scripts/generate.sh` (needs Docker) |
| Drift check | `scripts/check_drift.sh` |
| Smoke vs mock | `mock/run.sh server && mvn -q install -DskipTests && mvn -q -f examples/pom.xml compile exec:java` |

## Documentation

- Quick start: https://finatic.dev/docs/quick-start/quick-start
- Embed Connect: https://finatic.dev/docs/quick-start/account-grants
- API reference: https://finatic.dev/docs/api-reference
- OpenAPI: https://finatic.dev/openapi.json
- Python SDK: https://github.com/FinaticORG/FinaticServerSDK-Python
- Node SDK: https://github.com/FinaticORG/FinaticServerSDK-Node

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE).
The license covers this SDK only; use of the Finatic API and service is subject
to Finatic's terms of service.
