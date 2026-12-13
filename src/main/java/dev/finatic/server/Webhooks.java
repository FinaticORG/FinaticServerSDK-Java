// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.finatic.server.model.FDXSyncSummaryData;
import dev.finatic.server.model.FDXWebhookPayload;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verify Finatic webhook deliveries.
 *
 * <p>Finatic signs each delivery with HMAC-SHA256 over the exact raw request body, keyed with the
 * endpoint signing secret (its UTF-8 bytes, used as-is), and sends {@code Finatic-Signature:
 * sha256=<hex>} (mirrored as {@code X-Finatic-Signature}). The {@code Finatic-Timestamp} header is
 * not signed, so the replay window is measured from the signed body's {@code createdAt}.
 * Deliveries are at-least-once: deduplicate on {@code eventId}.
 */
public final class Webhooks {
  /** Default replay window. */
  public static final Duration DEFAULT_TOLERANCE = Duration.ofSeconds(300);
  /** Signature headers, checked in order. */
  public static final List<String> SIGNATURE_HEADERS = List.of("Finatic-Signature", "X-Finatic-Signature");
  /** Grouped-sync event types and their resource. */
  public static final Map<String, String> GROUPED_SYNC_EVENT_RESOURCES =
      Map.of("account.orders.updated", "orders", "account.transactions.updated", "transactions");

  private static final Pattern HEX_SHA256 = Pattern.compile("^[0-9a-fA-F]{64}$");
  private static final String PREFIX = "sha256=";
  private static final List<String> REQUIRED =
      List.of("companyAccountId", "createdAt", "environment", "eventId", "eventType", "resource");
  private static final ObjectMapper MAPPER = FinaticServer.createObjectMapper();

  private Webhooks() {}

  /** {@link #verify(byte[], Map, String, Duration, Instant)} with the 300s window and the current time. */
  public static WebhookEvent verify(byte[] rawBody, Map<String, ?> headers, String secret)
      throws WebhookVerificationException {
    return verify(rawBody, headers, secret, DEFAULT_TOLERANCE, Instant.now());
  }

  /** {@link #verify(byte[], Map, String, Duration, Instant)} at the current time. */
  public static WebhookEvent verify(byte[] rawBody, Map<String, ?> headers, String secret, Duration tolerance)
      throws WebhookVerificationException {
    return verify(rawBody, headers, secret, tolerance, Instant.now());
  }

  /**
   * Verifies a delivery and returns the decoded event.
   *
   * @param rawBody the request body exactly as received
   * @param headers request headers; names are matched case-insensitively and values may be a
   *     String or a collection of Strings (e.g. {@code HttpHeaders.map()} or a servlet header map)
   * @param secret the endpoint signing secret
   * @param tolerance replay window; null or zero skips it (e.g. a manual redelivery)
   * @param now the current time
   * @return the verified event
   * @throws WebhookVerificationException with a stable reason on any failure
   */
  public static WebhookEvent verify(byte[] rawBody, Map<String, ?> headers, String secret,
      Duration tolerance, Instant now) throws WebhookVerificationException {
    if (rawBody == null) {
      throw new IllegalArgumentException("finatic webhook: the raw request body is required");
    }
    if (secret == null || secret.isEmpty()) {
      throw new IllegalArgumentException("finatic webhook: the endpoint signing secret is required");
    }
    String signature = null;
    for (String name : SIGNATURE_HEADERS) {
      String v = header(headers, name);
      if (v != null && !v.trim().isEmpty()) {
        signature = v.trim();
        break;
      }
    }
    if (signature == null) {
      throw new WebhookVerificationException(WebhookVerificationException.MISSING_SIGNATURE,
          "Finatic-Signature header is missing");
    }
    if (!signature.startsWith(PREFIX) || !HEX_SHA256.matcher(signature.substring(PREFIX.length())).matches()) {
      throw new WebhookVerificationException(WebhookVerificationException.INVALID_SIGNATURE_FORMAT,
          "Finatic-Signature must be sha256=<hex>");
    }
    if (!verifySignature(rawBody, signature, secret)) {
      throw new WebhookVerificationException(WebhookVerificationException.SIGNATURE_MISMATCH,
          "webhook signature does not match");
    }

    JsonNode json;
    try {
      json = MAPPER.readTree(rawBody);
    } catch (Exception e) {
      json = null;
    }
    if (json == null || !json.isObject()) {
      throw new WebhookVerificationException(WebhookVerificationException.INVALID_PAYLOAD,
          "webhook body must be a JSON object");
    }
    OffsetDateTime createdAt = parseInstant(json.get("createdAt"));
    if (tolerance != null && !tolerance.isZero() && !tolerance.isNegative()) {
      if (createdAt == null) {
        throw new WebhookVerificationException(WebhookVerificationException.MISSING_TIMESTAMP,
            "webhook body has no valid createdAt");
      }
      double skew = Math.abs(Duration.between(createdAt.toInstant(), now).toMillis() / 1000.0);
      if (skew > tolerance.toMillis() / 1000.0) {
        throw new WebhookVerificationException(WebhookVerificationException.TIMESTAMP_OUTSIDE_TOLERANCE,
            String.format("webhook createdAt is %.0fs from now (tolerance %ds)", skew, tolerance.getSeconds()));
      }
    }
    for (String field : REQUIRED) {
      JsonNode v = json.get(field);
      if (v == null || v.isNull()) {
        throw new WebhookVerificationException(WebhookVerificationException.INVALID_PAYLOAD,
            "signature is valid but the body has no " + field);
      }
    }
    if (createdAt == null || !json.get("resource").isObject()) {
      throw new WebhookVerificationException(WebhookVerificationException.INVALID_PAYLOAD,
          "signature is valid but the body does not match FDXWebhookPayload");
    }
    FDXWebhookPayload payload;
    Map<String, Object> data;
    try {
      payload = MAPPER.treeToValue(json, FDXWebhookPayload.class);
      JsonNode d = json.get("data");
      data = d == null || d.isNull() ? new LinkedHashMap<>() : MAPPER.convertValue(d, MAPPER.getTypeFactory()
          .constructMapType(LinkedHashMap.class, String.class, Object.class));
    } catch (Exception e) {
      throw new WebhookVerificationException(WebhookVerificationException.INVALID_PAYLOAD,
          "signature is valid but the body does not match FDXWebhookPayload: " + e.getMessage());
    }
    FDXSyncSummaryData summary = null;
    if (GROUPED_SYNC_EVENT_RESOURCES.containsKey(json.get("eventType").asText())) {
      try {
        summary = decodeGroupedSync(json);
      } catch (IllegalArgumentException e) {
        throw new WebhookVerificationException(WebhookVerificationException.INVALID_PAYLOAD,
            "invalid grouped-sync event: " + e.getMessage());
      }
    }
    return new WebhookEvent(json, createdAt, data, payload, summary, rawBody);
  }

  /**
   * Whether {@code signatureHeader} ({@code sha256=<hex>}) matches HMAC-SHA256(secret, rawBody), in
   * constant time. Does not check the replay window; prefer {@link #verify}.
   */
  public static boolean verifySignature(byte[] rawBody, String signatureHeader, String secret) {
    if (signatureHeader == null || secret == null || secret.isEmpty()) {
      return false;
    }
    String sig = signatureHeader.trim();
    if (!sig.startsWith(PREFIX) || !HEX_SHA256.matcher(sig.substring(PREFIX.length())).matches()) {
      return false;
    }
    byte[] got = HexFormat.of().parseHex(sig.substring(PREFIX.length()));
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return MessageDigest.isEqual(got, mac.doFinal(rawBody));
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException("HmacSHA256 unavailable", e);
    }
  }

  /**
   * Returns the typed sync summary of a grouped-sync event (parsed body). Checks the event type,
   * resource scope and count variant but does not authenticate the delivery; call {@link #verify}
   * first.
   *
   * @throws IllegalArgumentException for non-grouped or malformed events
   */
  public static FDXSyncSummaryData decodeGroupedSync(JsonNode event) {
    String eventType = WebhookEvent.text(event, "eventType");
    String expected = eventType == null ? null : GROUPED_SYNC_EVENT_RESOURCES.get(eventType);
    if (expected == null) {
      throw new IllegalArgumentException("'" + eventType + "' is not a grouped-sync event");
    }
    JsonNode resource = event.get("resource");
    if (!expected.equals(WebhookEvent.text(resource, "resourceType"))) {
      throw new IllegalArgumentException("grouped event resourceType does not match eventType");
    }
    if (isBlank(WebhookEvent.text(resource, "accountId")) || isBlank(WebhookEvent.text(resource, "grantId"))) {
      throw new IllegalArgumentException("grouped event resource requires accountId and grantId");
    }
    JsonNode data = event.get("data");
    if (data == null || !data.isObject()) {
      throw new IllegalArgumentException("grouped-sync event has no data object");
    }
    for (String field : List.of("batchId", "changeCounts", "completedAt", "origin", "result")) {
      if (data.get(field) == null || data.get(field).isNull()) {
        throw new IllegalArgumentException("invalid grouped-sync data: no " + field);
      }
    }
    boolean hasFills = data.get("changeCounts").has("fillsCreated");
    if ("account.orders.updated".equals(eventType) && !hasFills) {
      throw new IllegalArgumentException("account.orders.updated requires changeCounts.fillsCreated");
    }
    if ("account.transactions.updated".equals(eventType) && hasFills) {
      throw new IllegalArgumentException("account.transactions.updated must not include changeCounts.fillsCreated");
    }
    try {
      return MAPPER.treeToValue(data, FDXSyncSummaryData.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("invalid grouped-sync data: " + e.getMessage(), e);
    }
  }

  private static boolean isBlank(String s) {
    return s == null || s.isEmpty();
  }

  private static String header(Map<String, ?> headers, String name) {
    if (headers == null) {
      return null;
    }
    for (Map.Entry<String, ?> e : headers.entrySet()) {
      if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
        Object v = e.getValue();
        if (v instanceof Collection<?> c) {
          v = c.isEmpty() ? null : c.iterator().next();
        } else if (v instanceof String[] arr) {
          v = arr.length == 0 ? null : arr[0];
        }
        if (v != null && !v.toString().isEmpty()) {
          return v.toString();
        }
      }
    }
    return null;
  }

  static OffsetDateTime parseInstant(JsonNode node) {
    if (node == null || !node.isTextual()) {
      return null;
    }
    String text = node.asText().trim();
    try {
      return OffsetDateTime.parse(text);
    } catch (DateTimeParseException ignored) {
      // try without an offset (UTC)
    }
    try {
      return LocalDateTime.parse(text).atOffset(ZoneOffset.UTC);
    } catch (DateTimeParseException e) {
      return null;
    }
  }
}
