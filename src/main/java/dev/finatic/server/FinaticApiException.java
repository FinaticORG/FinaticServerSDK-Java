// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.Map;

/** An API error: an error envelope ({@code {"error": {...}}}) or a non-2xx response. */
public class FinaticApiException extends RuntimeException {
  private static final long serialVersionUID = 1L;
  private final int statusCode;
  private final String code;
  private final String traceId;
  private final transient Map<String, Object> details;

  public FinaticApiException(int statusCode, String code, String message, String traceId,
      Map<String, Object> details, Throwable cause) {
    super(format(statusCode, code, message), cause);
    this.statusCode = statusCode;
    this.code = code;
    this.traceId = traceId;
    this.details = details == null ? Collections.emptyMap() : details;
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

  static FinaticApiException fromEnvelope(Map<String, Object> error, String traceId, int status) {
    return fromEnvelope(error, traceId, status, null);
  }

  static FinaticApiException fromEnvelope(Map<String, Object> error, String traceId, int status, Throwable cause) {
    Object message = error.get("message");
    Object code = error.get("code");
    return new FinaticApiException(status, code == null ? null : code.toString(),
        message == null ? null : message.toString(), traceId, error, cause);
  }

  @SuppressWarnings("unchecked")
  static FinaticApiException fromApiException(ApiException e, ObjectMapper mapper) {
    String body = e.getResponseBody();
    if (body != null && !body.isEmpty()) {
      try {
        JsonNode node = mapper.readTree(body);
        if (node != null && node.path("error").isObject()) {
          Map<String, Object> error = mapper.convertValue(node.get("error"), Map.class);
          String trace = node.path("trace_id").isTextual() ? node.get("trace_id").asText() : null;
          return fromEnvelope(error, trace, e.getCode(), e);
        }
      } catch (Exception ignored) {
        // not JSON; fall through
      }
    }
    return new FinaticApiException(e.getCode(), null, e.getMessage(), null,
        body == null ? null : Map.of("body", body), e);
  }
}
