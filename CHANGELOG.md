# Changelog

## Unreleased

### Features

- **webhooks:** signature v2. `Finatic-Signature-Timestamp` + `Finatic-Signature-V2`
  sign `<send time>.<body>`; the replay window is measured on the signed send time
  (not the body `createdAt`), so late deliveries verify. v1-only deliveries still verify
  (no freshness check). `Webhooks.verify(..., List<String> secrets, ...)` accepts several
  secrets for rotation.

### BREAKING CHANGES

- **webhooks:** removed the summary events `account.orders.updated` and
  `account.transactions.updated`, `Webhooks.decodeGroupedSync`,
  `Webhooks.GROUPED_SYNC_EVENT_RESOURCES` and `WebhookEvent.getSyncSummary()`. Use the
  per-item `order.*` / `account.transaction.created` events. `account.risk.updated` is
  now in the catalog.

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
