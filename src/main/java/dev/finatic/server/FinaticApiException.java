// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.List;
import java.util.Map;

/** An API error: an error envelope ({@code {"error": {...}}}) or a non-2xx response. */
public class FinaticApiException extends RuntimeException {
  private static final long serialVersionUID = 1L;
  private final int statusCode;
  private final String code;
  private final String traceId;
  private final transient Map<String, Object> details;
  private final String field;
  private final String category;
  private final Duration retryAfter;

  public FinaticApiException(int statusCode, String code, String message, String traceId,
      Map<String, Object> details, Throwable cause) {
    this(statusCode, code, message, traceId, details, cause, null, null, null);
  }

  FinaticApiException(int statusCode, String code, String message, String traceId,
      Map<String, Object> details, Throwable cause, String field, String category, Duration retryAfter) {
    super(format(statusCode, code, message), cause);
    this.statusCode = statusCode;
    this.code = code;
    this.traceId = traceId;
    this.details = details == null ? Collections.emptyMap() : details;
    this.field = field == null || field.isEmpty() ? null : field;
    this.category = category == null || category.isEmpty() ? null : category;
    this.retryAfter = retryAfter;
  }

  private static String format(int status, String code, String message) {
    String msg = message == null || message.isEmpty() ? "request failed" : message;
    if (code != null && !code.isEmpty()) {
      msg = code + ": " + msg;
    }
    return status != 0 ? "finatic: " + msg + " (HTTP " + status + ")" : "finatic: " + msg;
  }

  /** HTTP status (for an error envelope inside a 2xx, the envelope's {@code error.status}); 0 when unknown. */
  public int getStatusCode() { return statusCode; }
  /** Stable error code from the envelope, may be null. */
  public String getCode() { return code; }
  /** Request trace id, may be null. */
  public String getTraceId() { return traceId; }
  /** The raw error object. */
  public Map<String, Object> getDetails() { return details; }

  /** The offending request field (error.field, error.details.field, first error.fields[].path, first error.details.errors[].loc, or a 422 detail[].loc), null when none. */
  public String getField() { return field; }
  /** Error category from the envelope, null when absent. */
  public String getCategory() { return category; }
  /** Parsed Retry-After of the failed response, null when absent. */
  public Duration getRetryAfter() { return retryAfter; }

  static FinaticApiException fromEnvelope(Map<String, Object> error, String traceId, int status) {
    return fromEnvelope(error, traceId, status, null);
  }

  static FinaticApiException fromEnvelope(Map<String, Object> error, String traceId, int status, Throwable cause) {
    return fromEnvelope(error, traceId, status, cause, null);
  }

  static FinaticApiException fromEnvelope(Map<String, Object> error, String traceId, int status, Throwable cause,
      Duration retryAfter) {
    if (status == 0) {
      // An error envelope inside an HTTP 2xx: the envelope's own status is the real one.
      status = envelopeStatus(error.get("status"));
    }
    Object message = error.get("message");
    Object code = error.get("code");
    String category = categoryOf(error.get("category"), code, message, status);
    String trace = traceId;
    if ((trace == null || trace.isEmpty()) && error.get("trace_id") instanceof String t && !t.isEmpty()) {
      trace = t;
    }
    return new FinaticApiException(status, code instanceof String c && !c.isBlank() ? c : category,
        message == null ? null : message.toString(), trace, error, cause, fieldOf(error), category, retryAfter);
  }

  private static int envelopeStatus(Object value) {
    if (value instanceof Number n) {
      return n.intValue();
    }
    if (value instanceof String t) {
      try {
        return Integer.parseInt(t.trim());
      } catch (NumberFormatException e) {
        return 0;
      }
    }
    return 0;
  }

  /** Whether trying again later may succeed: true exactly for HTTP 429, 502, 503, 504. */
  public boolean isRetryable() { return RetryPolicy.isRetryableStatus(statusCode); }

  /** The stable error categories. */
  static final Set<String> CATEGORIES = Set.of("AUTHENTICATION", "AUTHORIZATION", "VALIDATION", "RATE_LIMITED",
      "REAUTH_REQUIRED", "PROVIDER_ERROR", "CONFLICT", "NOT_FOUND", "INTERNAL");
  private static final Map<String, String> LEGACY_CODE_CATEGORY = Map.of("AUTH_ERROR", "AUTHENTICATION",
      "ACCESS_DENIED", "AUTHORIZATION", "VALIDATION_ERROR", "VALIDATION", "SESSION_NOT_FOUND", "NOT_FOUND",
      "ACCOUNT_NOT_FOUND", "NOT_FOUND");
  private static final Map<Integer, String> STATUS_CATEGORY = Map.of(401, "AUTHENTICATION", 403, "AUTHORIZATION",
      404, "NOT_FOUND", 409, "CONFLICT", 422, "VALIDATION", 429, "RATE_LIMITED");

  /** The category the API sent, else the code when it is one, else legacy code, message hints, then HTTP status. */
  static String categoryOf(Object category, Object code, Object message, int status) {
    if (category instanceof String c && CATEGORIES.contains(c)) {
      return c;
    }
    if (code instanceof String c) {
      if (CATEGORIES.contains(c)) {
        return c;
      }
      if (LEGACY_CODE_CATEGORY.containsKey(c)) {
        return LEGACY_CODE_CATEGORY.get(c);
      }
    }
    String text = message instanceof String m ? m.toLowerCase(Locale.ROOT) : "";
    if (text.contains("reauth") || text.contains("re-authoriz")) {
      return "REAUTH_REQUIRED";
    }
    if (text.contains("provider") || text.contains("broker")) {
      return "PROVIDER_ERROR";
    }
    return STATUS_CATEGORY.getOrDefault(status, "INTERNAL");
  }

  private static String fieldOf(Map<String, Object> error) {
    if (error.get("field") instanceof String f && !f.isEmpty()) {
      return f;
    }
    if (error.get("details") instanceof Map<?, ?> d && d.get("field") instanceof String f && !f.isEmpty()) {
      return f;
    }
    if (error.get("fields") instanceof List<?> l) {
      for (Object item : l) {
        if (item instanceof Map<?, ?> m && m.get("path") instanceof String f && !f.isEmpty()) {
          return f;
        }
      }
    }
    if (error.get("details") instanceof Map<?, ?> d && d.get("errors") instanceof List<?> l) {
      for (Object item : l) {
        if (item instanceof Map<?, ?> m && m.get("loc") instanceof List<?> loc && !loc.isEmpty()) {
          StringBuilder sb = new StringBuilder();
          for (Object part : loc) {
            if (sb.length() > 0) {
              sb.append('.');
            }
            sb.append(part);
          }
          return sb.toString();
        }
      }
    }
    return null;
  }

  private static String locOf(JsonNode node) {
    for (JsonNode item : node.path("detail")) {
      JsonNode loc = item.path("loc");
      if (loc.isArray() && !loc.isEmpty()) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : loc) {
          if (sb.length() > 0) {
            sb.append('.');
          }
          sb.append(part.asText());
        }
        return sb.toString();
      }
    }
    return null;
  }

  private static String header(ApiException e, String name) {
    return e.getResponseHeaders() == null ? null : e.getResponseHeaders().firstValue(name).orElse(null);
  }

  private static final ObjectMapper MAPPER = FinaticServer.createObjectMapper();

  /**
   * Converts the generated {@link ApiException} thrown by a call on {@code accounts()},
   * {@code sessions()}, ... into the typed error (status, code, field, traceId, details).
   */
  public static FinaticApiException from(ApiException e) {
    return fromApiException(e, MAPPER);
  }

  @SuppressWarnings("unchecked")
  static FinaticApiException fromApiException(ApiException e, ObjectMapper mapper) {
    String body = e.getResponseBody();
    Duration retryAfter = e.getResponseHeaders() == null ? null
        : RetryPolicy.parseRetryAfter(e.getResponseHeaders().firstValue("Retry-After").orElse(null), Instant.now())
            .orElse(null);
    String headerTrace = header(e, "X-Trace-Id");
    if (headerTrace == null || headerTrace.isEmpty()) {
      headerTrace = header(e, "X-Request-Id");
    }
    String field = null;
    String message = null;
    String trace = headerTrace == null || headerTrace.isEmpty() ? null : headerTrace;
    if (body != null && !body.isEmpty()) {
      try {
        JsonNode node = mapper.readTree(body);
        if (node != null && node.path("trace_id").isTextual() && !node.get("trace_id").asText().isEmpty()) {
          trace = node.get("trace_id").asText();
        }
        if (node != null && node.path("error").isObject()) {
          Map<String, Object> error = mapper.convertValue(node.get("error"), Map.class);
          return fromEnvelope(error, trace, e.getCode(), e, retryAfter);
        }
        if (node != null) {
          field = locOf(node);
          for (String key : new String[] {"message", "detail", "title"}) {
            if (node.path(key).isTextual() && !node.get(key).asText().isEmpty()) {
              message = node.get(key).asText();
              break;
            }
          }
        }
      } catch (Exception ignored) {
        // not JSON; fall through
      }
    }
    message = message != null ? message : e.getMessage();
    String category = categoryOf(null, null, message, e.getCode());
    return new FinaticApiException(e.getCode(), category, message, trace,
        body == null ? null : Map.of("body", body), e, field, category, retryAfter);
  }
}
