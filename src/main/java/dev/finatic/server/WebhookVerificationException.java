// Hand-written (not generated).
package dev.finatic.server;

/** A webhook delivery failed verification. {@link #getReason()} is a stable code. */
public class WebhookVerificationException extends Exception {
  private static final long serialVersionUID = 1L;

  public static final String MISSING_SIGNATURE = "missing_signature";
  public static final String INVALID_SIGNATURE_FORMAT = "invalid_signature_format";
  public static final String SIGNATURE_MISMATCH = "signature_mismatch";
  public static final String INVALID_PAYLOAD = "invalid_payload";
  public static final String MISSING_TIMESTAMP = "missing_timestamp";
  public static final String TIMESTAMP_OUTSIDE_TOLERANCE = "timestamp_outside_tolerance";

  private final String reason;

  public WebhookVerificationException(String reason, String message) {
    super("finatic webhook: " + reason + ": " + message);
    this.reason = reason;
  }

  /** One of the reason constants on this class. */
  public String getReason() {
    return reason;
  }
}
