// Hand-written (not generated).
package dev.finatic.server;

/**
 * Live or sandbox data ({@code X-Finatic-Environment}). Broker paper/sim accounts stay LIVE;
 * SANDBOX is Finatic synthetic data ({@code fntc_sandbox_} keys).
 */
public enum Environment {
  LIVE("live"),
  SANDBOX("sandbox");

  private final String value;

  Environment(String value) {
    this.value = value;
  }

  /** Wire value. */
  public String value() {
    return value;
  }

  /**
   * Environment for a client: an explicit choice wins, then the
   * {@code FINATIC_API_ENVIRONMENT} variable ({@code live} or {@code sandbox}), then the key
   * prefix ({@code fntc_sandbox_} keys are sandbox), otherwise live.
   */
  public static Environment resolve(String apiKey, Environment explicit) {
    if (explicit != null) {
      return explicit;
    }
    String fromEnv = System.getenv("FINATIC_API_ENVIRONMENT");
    if ("sandbox".equals(fromEnv)) {
      return SANDBOX;
    }
    if ("live".equals(fromEnv)) {
      return LIVE;
    }
    return apiKey != null && apiKey.startsWith("fntc_sandbox_") ? SANDBOX : LIVE;
  }
}
