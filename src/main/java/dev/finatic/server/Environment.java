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
}
