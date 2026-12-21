// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.ArrayList;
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
 * <p>Finatic signs each delivery two ways. v1: {@code Finatic-Signature: sha256=<hex>}, HMAC-SHA256
 * over the exact raw body. v2: {@code Finatic-Signature-Timestamp} (Unix seconds of the send
 * attempt) and {@code Finatic-Signature-V2: v2=<hex>}, HMAC-SHA256 over {@code <timestamp>.<raw
 * body>}, so the replay window is measured on the signed send time and never on the event time.
 * Every header is mirrored as {@code X-Finatic-*}. During a secret rotation the sender lists one
 * signature per active secret, comma-separated; pass all active secrets to accept any. The {@code
 * Finatic-Timestamp} header (event time) is unsigned and ignored. A v1-only delivery verifies
 * without a freshness check. Deliveries are at-least-once: deduplicate on {@code eventId}.
 */
public final class Webhooks {
  /** Default replay window. */
  public static final Duration DEFAULT_TOLERANCE = Duration.ofSeconds(300);
  /** v1 signature headers, checked in order. */
  public static final List<String> SIGNATURE_HEADERS = List.of("Finatic-Signature", "X-Finatic-Signature");
  /** v2 send-time (Unix seconds) headers, checked in order. */
  public static final List<String> SIGNATURE_TIMESTAMP_HEADERS =
      List.of("Finatic-Signature-Timestamp", "X-Finatic-Signature-Timestamp");
  /** v2 signature headers, checked in order. */
  public static final List<String> SIGNATURE_V2_HEADERS = List.of("Finatic-Signature-V2", "X-Finatic-Signature-V2");

  private static final Pattern UNIX_SECONDS = Pattern.compile("^[0-9]{1,12}$");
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

  /** Single-secret form of {@link #verify(byte[], Map, List, Duration, Instant)}. */
  public static WebhookEvent verify(byte[] rawBody, Map<String, ?> headers, String secret,
      Duration tolerance, Instant now) throws WebhookVerificationException {
    if (secret == null || secret.isEmpty()) {
      throw new IllegalArgumentException("finatic webhook: the endpoint signing secret is required");
    }
    return verify(rawBody, headers, List.of(secret), tolerance, now);
  }

  /** Secret-rotation form: 300s window, current time. */
  public static WebhookEvent verify(byte[] rawBody, Map<String, ?> headers, List<String> secrets)
      throws WebhookVerificationException {
    return verify(rawBody, headers, secrets, DEFAULT_TOLERANCE, Instant.now());
  }

  /**
   * Verifies a delivery and returns the decoded event.
   *
   * <p>With the v2 headers the signature covers {@code <Finatic-Signature-Timestamp>.<body>} and
   * the replay window is checked against that signed send time only (never the body's {@code
   * createdAt}). A v1-only delivery is verified without a freshness check.
   *
   * @param rawBody the request body exactly as received
   * @param headers request headers; names are matched case-insensitively and values may be a
   *     String or a collection of Strings (e.g. {@code HttpHeaders.map()} or a servlet header map)
   * @param secrets active endpoint signing secrets (more than one only during a rotation); the
   *     delivery is authentic if any secret matches any signature
   * @param tolerance replay window on the send time; null or zero skips it (e.g. a manual
   *     redelivery)
   * @param now the current time
   * @return the verified event
   * @throws WebhookVerificationException with a stable reason on any failure
   */
  public static WebhookEvent verify(byte[] rawBody, Map<String, ?> headers, List<String> secrets,
      Duration tolerance, Instant now) throws WebhookVerificationException {
    if (rawBody == null) {
      throw new IllegalArgumentException("finatic webhook: the raw request body is required");
    }
    List<String> active = new ArrayList<>();
    if (secrets != null) {
      for (String s : secrets) {
        if (s != null && !s.isEmpty()) {
          active.add(s);
        }
      }
    }
    if (active.isEmpty()) {
      throw new IllegalArgumentException("finatic webhook: the endpoint signing secret is required");
    }
    String tsText = firstHeader(headers, SIGNATURE_TIMESTAMP_HEADERS);
    String v2Text = firstHeader(headers, SIGNATURE_V2_HEADERS);
    String v1Text = firstHeader(headers, SIGNATURE_HEADERS);
    if (tsText != null && v2Text != null) {
      if (!UNIX_SECONDS.matcher(tsText).matches()) {
        throw new WebhookVerificationException(WebhookVerificationException.INVALID_SIGNATURE_FORMAT,
            "Finatic-Signature-Timestamp must be Unix seconds");
      }
      List<byte[]> sigs = parseSignatures(v2Text, "v2=");
      if (sigs == null) {
        throw new WebhookVerificationException(WebhookVerificationException.INVALID_SIGNATURE_FORMAT,
            "Finatic-Signature-V2 must be v2=<64 hex>[,v2=<64 hex>...]");
      }
      byte[] prefix = (tsText + ".").getBytes(StandardCharsets.UTF_8);
      byte[] signed = new byte[prefix.length + rawBody.length];
      System.arraycopy(prefix, 0, signed, 0, prefix.length);
      System.arraycopy(rawBody, 0, signed, prefix.length, rawBody.length);
      if (!anyMatches(signed, sigs, active)) {
        throw new WebhookVerificationException(WebhookVerificationException.SIGNATURE_MISMATCH,
            "webhook signature does not match");
      }
      if (tolerance != null && !tolerance.isZero() && !tolerance.isNegative()) {
        long sent = Long.parseLong(tsText);
        double skew = Math.abs(now.getEpochSecond() - sent);
        if (skew > tolerance.toMillis() / 1000.0) {
          throw new WebhookVerificationException(WebhookVerificationException.TIMESTAMP_OUTSIDE_TOLERANCE,
              String.format("webhook send time is %.0fs from now (tolerance %ds)", skew, tolerance.getSeconds()));
        }
      }
    } else if (tsText != null || v2Text != null) {
      throw new WebhookVerificationException(WebhookVerificationException.INVALID_SIGNATURE_FORMAT,
          "Finatic-Signature-Timestamp and Finatic-Signature-V2 must be sent together");
    } else if (v1Text != null) {
      List<byte[]> sigs = parseSignatures(v1Text, PREFIX);
      if (sigs == null) {
        throw new WebhookVerificationException(WebhookVerificationException.INVALID_SIGNATURE_FORMAT,
            "Finatic-Signature must be sha256=<hex>");
      }
      if (!anyMatches(rawBody, sigs, active)) {
        throw new WebhookVerificationException(WebhookVerificationException.SIGNATURE_MISMATCH,
            "webhook signature does not match");
      }
    } else {
      throw new WebhookVerificationException(WebhookVerificationException.MISSING_SIGNATURE,
          "Finatic-Signature header is missing");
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
    return new WebhookEvent(json, createdAt, data, payload, rawBody);
  }

  /**
   * Whether {@code signatureHeader} ({@code sha256=<hex>}) matches HMAC-SHA256(secret, rawBody), in
   * constant time. v1 only; does not check the replay window; prefer {@link #verify}.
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

  private static String firstHeader(Map<String, ?> headers, List<String> names) {
    for (String name : names) {
      String v = header(headers, name);
      if (v != null && !v.trim().isEmpty()) {
        return v.trim();
      }
    }
    return null;
  }

  /** Parses "{prefix}{64 hex}[,{prefix}{64 hex}...]"; null when malformed. */
  private static List<byte[]> parseSignatures(String text, String prefix) {
    List<byte[]> out = new ArrayList<>();
    for (String part : text.split(",", -1)) {
      String p = part.trim();
      if (!p.startsWith(prefix) || !HEX_SHA256.matcher(p.substring(prefix.length())).matches()) {
        return null;
      }
      out.add(HexFormat.of().parseHex(p.substring(prefix.length())));
    }
    return out.isEmpty() ? null : out;
  }

  /** Every secret is compared with every signature (no early exit), in constant time each. */
  private static boolean anyMatches(byte[] signed, List<byte[]> sigs, List<String> secrets) {
    boolean matched = false;
    try {
      for (String secret : secrets) {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] want = mac.doFinal(signed);
        for (byte[] got : sigs) {
          if (MessageDigest.isEqual(got, want)) {
            matched = true;
          }
        }
      }
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException("HmacSHA256 unavailable", e);
    }
    return matched;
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
