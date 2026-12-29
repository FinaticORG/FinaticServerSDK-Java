# Changelog

## 0.10.0

### Features

- **spec:** regenerate from FinaticAPI 685fb72d5c0c

## 0.9.0

### Features

- **spec:** regenerate from FinaticAPI 6de5e3eb6fa5

### Fixes

- **spec:** accept a null order leg quantity (#97)

## 0.8.0

### Features

- **spec:** regenerate from FinaticAPI c932ec58fe04
- **spec:** regenerate from FinaticAPI eb5941eb6a24
- **spec:** regenerate from FinaticAPI b899401e433d

## 0.7.0

### Features

- **spec:** regenerate from FinaticAPI d3de7052fb65 (#77)

## 0.6.0

### Features

- **spec:** regenerate from FinaticAPI 0876fb6c55d9
- **spec:** regenerate from FinaticAPI 82fae9500460

### Fixes

- **realtime:** pass new createRealtimeTicket args

### Other changes

- re-pin sdk-tooling to 2fbe51f (#70)

## 0.5.0

### Breaking changes

- **realtime:** run the client against the shared protocol simulator; earliestSequence is nullable (SDK-F5 / SDK-CL15) (#48)

### Features

- **spec:** regenerate from FinaticAPI 4c04e6b51d19 (#63)
- **spec:** regenerate from FinaticAPI 236160a5eae0 (#57)
- **webhooks:** signature v2 (signed send time), multi-secret verify, drop summary events (#42)
- **spec:** regenerate from FinaticAPI 18aca0457a39
- **spec:** regenerate from FinaticAPI 8c5baeb53037
- **spec:** regenerate from FinaticAPI a48f378d79fa (#38)
- **spec:** regenerate from FinaticAPI 60f1d6f0f2dc (#36)
- **spec:** regenerate from FinaticAPI 8924fc98946d (#30)
- **spec:** regenerate from FinaticAPI 331e51abaa99 (#29)

### Fixes

- **realtime:** send ticket as first auth message, not in URL (OUT-20) (#47)
- decimals stay exact on webhook, untyped and body paths (COV15-04) (#55)
- **models:** an enum value newer than the SDK reads as UNKNOWN_DEFAULT_OPEN_API, not null (COV15-05) (#54)
- **realtime:** handlers outside the lock, exact decimals, surface connect failures (COV15-04/11/27) (#53)
- **realtime:** close frame waits for the queued frames; deterministic ordering test (flaky resume-gap simulator scenario) (#52)
- per-call environment wins; stalled pagination throws; redact secrets (COV15) (#51)

### Other changes

- Sync main into develop before release (12-21) (#64)
- re-pin shared .github workflows to main d0e7a15 (#62)
- structure cleanup (linguist-generated, hand-written table, workflow test out of tests/) (#61)
- **conformance:** run the shared pagination vectors (SDK-CL8) (#60)
- architecture overview, how we work, docs checklist (#59)
- coverage floor just under current actual (COV-22) (#58)
- **spec:** regenerate from API develop; drop grouped-sync decoder so verify accepts any validly signed body (COV15-03/07) (#50)
- **ci:** re-pin sdk-tooling to .github 6ba4153 (realtime conformance, gitleaks test-data allowlist) (#49)
- check the conformance vector copy in CI (conformance_dir) (#46)
- **conformance:** shared cross-SDK vectors + fixes (portal asset_types alias, error category/code/retryable/trace header) (#45)
- **tooling:** shared sdk-tooling, thin workflows, one release system (#44)
- the API contract is the one owner of this SDK's surface (#43)
- **spec:** fail curation if a broker-credential route or model survives
- **spec:** name analytics and holdings operations (#37)
- **spec-sync:** regenerate only when the FinaticAPI spec hash changed (#33)
- spec-sync starts CI, auto-merges and closes superseded regen PRs

### Notes

- **Fix (realtime):** a close (for example from `unsubscribe`) is sent after the frames queued before it instead of overtaking them, so a `resume` or `subscribe` sent just before closing is no longer lost.
- **Fix (models):** an enum value newer than this SDK (a new order status, order type or asset type) now reads as the enum's `UNKNOWN_DEFAULT_OPEN_API` constant. Before, `createObjectMapper()` read it as `null`, so `order.getStatus() == ...` silently misclassified it. **BREAKING (source):** every generated enum has the extra constant, so an exhaustive `switch` needs a default arm. The raw string is not kept (COV15-05).
- **Fix (realtime):** event handlers and status/error/gap listeners run on the client's executor, in order, one at a time and outside the client lock, so a slow or blocking handler no longer stalls pings, subscribe, close or reads (COV15-11).
- **Fix (realtime):** numbers with a fraction in event maps are `BigDecimal`, not `Double`, so a quantity or balance with many digits is not rounded (COV15-04). Integers stay `Integer`/`Long`.
- **BREAKING (decimals, COV15-04):** money, price, quantity, balance, fee and rate values never pass through a binary double. The shared object mapper (`FinaticServer.createObjectMapper()`, used for REST bodies and responses and for `Webhooks.verify`) reads untyped numbers with a fraction as `BigDecimal` (so `WebhookEvent.getData()` values and `Object`-typed model fields change from `Double` to `BigDecimal`; integers stay `Integer`/`Long`), keeps every digit in `JsonNode` trees, and writes `BigDecimal` as plain digits (`0.000000000000000001`, never `1E-18`). Typed models already used `BigDecimal`. The shared `decimal.json` vectors are vendored and run through the REST model, webhook and realtime decoders and the order-body writer. Tooling is pinned to the merged `.github` #49 sha (ca4c809).
- **Feature (decimals, COV15-04):** order inputs also accept a native `double`/`float` for compatibility. `Decimals.of(double)` converts with the shortest round-trip digits (`0.1` -> `0.1`, never the binary expansion), and a raw `Double`/`Float` in an untyped body is written the same way as an exact JSON number; `NaN` and infinities are rejected. Not a breaking change.
- **Fix (realtime):** after 5 consecutive failed connection attempts `onError` receives a `connect_failed` error (and again every 5 attempts) while the client keeps retrying; before, a dead network or wrong URL stayed silent (COV15-27).
- **Fix (environment):** a per-call `xFinaticEnvironment` argument (for example `placeOrder(..., "sandbox")`) is no longer overwritten by the client's environment; the client environment is now only the default when the call sets none.
- **Fix (pagination):** **BREAKING (behavior):** `iterate*` and `Pagination.byPageToken`/`byOffset` throw `FinaticApiException` with code `Pagination.PAGINATION_STALLED` when `has_more` is true but the next token or offset is missing, repeats an earlier page (A-B-A loops included) or does not advance. They used to stop silently, so a truncated listing looked complete.
- **Fix (errors):** an error envelope inside an HTTP 2xx keeps the envelope's `error.status`, so `getStatusCode()`, `getCategory()` and `isRetryable()` reflect a 429/503 instead of 0/INTERNAL/false.
- **Fix (realtime):** events without an `eventId` are no longer deduplicated against each other (the second one used to be dropped). One shared `HttpClient` serves every realtime socket instead of a new one per reconnect, and a failed frame send no longer skips every later frame on that socket.
- **Security:** `Session.toString()` and `RealtimeClient.Ticket.toString()` redact the session id, ticket and ticket URL, and an invalid portal URL error no longer includes the (secret) URL.
- **Docs:** the modify-order example and tests use the wire fields `orderQty`, `action`, `price`, `stopPrice`; the order-schema route is `getOrderSchemas` (`/order-schemas`).
- **Feature (webhooks):** signature v2. `Finatic-Signature-Timestamp` + `Finatic-Signature-V2` sign `<send time>.<body>`; the replay window is measured on the signed send time (not the body `createdAt`), so late deliveries verify. v1-only deliveries still verify (no freshness check). `Webhooks.verify(..., List<String> secrets, ...)` accepts several secrets for rotation.
- **BREAKING (webhooks):** the summary events `account.orders.updated` and `account.transactions.updated` are no longer in the event catalog; use the per-item `order.*` / `account.transaction.created` events. `account.risk.updated` is now in the catalog.
- **Fix (webhooks):** `Webhooks.verify` no longer rejects a validly signed delivery whose data shape is unknown. **BREAKING:** the API dropped grouped-sync summaries, so `decodeGroupedSync`, `GROUPED_SYNC_EVENT_RESOURCES` and `WebhookEvent.getSyncSummary()` are removed. Signature verification is unchanged.
- **Spec:** regenerated from FinaticAPI develop: adds `createConnectLink`, `rotateWebhookSecret`, `resumeWebhookSubscription`, `listWebhookRedeliveries`, `createWebhookRedelivery`, `getWebhookRedelivery`. **BREAKING:** removes `CompanyApi` (mt-ingest-host) and `iterateAccountResource`, both removed from the API. List `meta` is the typed `PageMeta`; `Pagination.Page.of(rows, meta)` builds a page from it.
- **BREAKING (realtime):** `ResumeGap.earliestSequence` is now `Long` (null when the server holds no events) instead of `long`: source-compatible for readers that box it, but binary-incompatible and a null-check is needed.

## 0.4.1

### Fixes

- **sdk:** extract field from details.errors[].loc, public FinaticApiException.from, README fixes

## 0.4.0

### Features

- **sdk:** helper-layer parity (realtime client, error field/category/retryAfter, idempotency guard, environment accessor, timeout)

## 0.3.0

### Features

- **spec:** regenerate from FinaticAPI 3c69819a995e

## 0.2.0

### Features

- **spec:** regenerate from FinaticAPI 6e52f604; infer environment from the API key prefix

### Fixes

- **mock:** mock accounts carry the now-required syncStatus
- **examples:** use typed accounts in the examples
- **ci:** remove unconditional dependency auto-enable (#10)
- **ci:** stage release and spec-sync changes with plain git add -A

## 0.1.0

First release of the Java server SDK, at parity with the Python and Node
server SDKs. Licensed under the Apache License, Version 2.0.

### Features

- Generated client (`java.net.http`, Jackson) for the curated FinaticAPI
  server surface (38 operations: sessions, accounts, orders, fills, positions,
  balances, transactions, account grants, integrations, user lifecycle,
  webhook subscriptions) from FinaticORG/FinaticAPI@fd1d64a with
  openapi-generator 7.18.0.
- `FinaticServer` client with `getToken`, `startSession` (reports
  `isAuthenticated`, `getStatus`, `isProvidedUserIdRejected`,
  `isPortalConnectionManagementPending`), `getPortalUrl` with
  `PortalOptions`, and the generated APIs wired to the same HTTP stack.
- `Webhooks.verify`: HMAC-SHA256 over the raw body (`Finatic-Signature` /
  `X-Finatic-Signature: sha256=<hex>`), constant-time compare, replay window
  on the signed `createdAt` (300 s default), stable failure reasons,
  grouped-sync summaries decoded into `getSyncSummary()`, newer event types
  accepted. Verified against the sender-signed fixtures shared with the Python
  and Node SDKs.
- Retries for idempotent requests (GET/HEAD/OPTIONS, writes with an
  `Idempotency-Key`) on 429/502/503/504 and connection errors, full-jitter
  backoff, `Retry-After` honored up to 60 s. `maxRetries` /
  `FINATIC_MAX_RETRIES`.
- Pagination: `iterateOrders`, `iteratePositions`, `iterateBalances`,
  `iterateTransactions`, `iterateAccountResource` (page tokens) and
  `iterateOrderFills` (offsets), as lazy `Iterable`s with `stream()`.
- Unknown enum values in responses read as `null` instead of failing the
  response.
- `X-Finatic-SDK: finatic-server-java/<version>` on every request.

### Notes

- The API key (`x-api-key`) is now sent only to the company API-key routes
  (`/api/v1/session/init`, `/api/v1/sessions...`), matching the Go SDK;
  session-scoped calls carry `x-session-id` alone.
- Tests pin the `startSession` result (session id, company id, user id,
  status, flags) and that `placeOrder` / `modifyOrder` send the free-form order
  fields (including provider-specific ones) in a non-empty `{"order": ...}`
  body.
