// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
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

  /** HTTP status, 0 when the error came in a 2xx envelope. */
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
    Object message = error.get("message");
    Object code = error.get("code");
    Object category = error.get("category");
    return new FinaticApiException(status, code == null ? null : code.toString(),
        message == null ? null : message.toString(), traceId, error, cause, fieldOf(error),
        category == null ? null : category.toString(), retryAfter);
  }

  private static String fieldOf(Map<String, Object> error) {
    if (error.get("field") instanceof String f && !f.isEmpty()) {
      return f;
    }
    if (error.get("details") instanceof Map<?, ?> d && d.get("field") instanceof String f && !f.isEmpty()) {
      return f;
    }
    if (error.get("fields") instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> m
        && m.get("path") instanceof String f && !f.isEmpty()) {
      return f;
    }
    if (error.get("details") instanceof Map<?, ?> d && d.get("errors") instanceof List<?> l && !l.isEmpty()
        && l.get(0) instanceof Map<?, ?> m && m.get("loc") instanceof List<?> loc && !loc.isEmpty()) {
      StringBuilder sb = new StringBuilder();
      for (Object part : loc) {
        if (sb.length() > 0) {
          sb.append('.');
        }
        sb.append(part);
      }
      return sb.toString();
    }
    return null;
  }

  private static String locOf(JsonNode node) {
    JsonNode loc = node.path("detail").path(0).path("loc");
    if (!loc.isArray() || loc.isEmpty()) {
      return null;
    }
    StringBuilder sb = new StringBuilder();
    for (JsonNode part : loc) {
      if (sb.length() > 0) {
        sb.append('.');
      }
      sb.append(part.asText());
    }
    return sb.toString();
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
    String field = null;
    if (body != null && !body.isEmpty()) {
      try {
        JsonNode node = mapper.readTree(body);
        if (node != null && node.path("error").isObject()) {
          Map<String, Object> error = mapper.convertValue(node.get("error"), Map.class);
          String trace = node.path("trace_id").isTextual() ? node.get("trace_id").asText() : null;
          return fromEnvelope(error, trace, e.getCode(), e, retryAfter);
        }
        if (node != null) {
          field = locOf(node);
        }
      } catch (Exception ignored) {
        // not JSON; fall through
      }
    }
    return new FinaticApiException(e.getCode(), null, e.getMessage(), null,
        body == null ? null : Map.of("body", body), e, field, null, retryAfter);
  }
}
