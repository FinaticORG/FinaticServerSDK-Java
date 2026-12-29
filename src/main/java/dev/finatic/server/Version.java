// Hand-written (not generated).
package dev.finatic.server;

/** SDK identity, sent on every request as {@code X-Finatic-SDK: finatic-server-java/<version>}. */
public final class Version {
  /** The SDK release. The release workflow refuses a tag that does not match it. */
  public static final String VERSION = "0.10.0";
  /** SDK name in the X-Finatic-SDK header. */
  public static final String SDK_NAME = "finatic-server-java";
  /** Header name. It carries no user data. */
  public static final String SDK_HEADER_NAME = "X-Finatic-SDK";
  /** Header value. */
  public static final String SDK_HEADER_VALUE = SDK_NAME + "/" + VERSION;

  private Version() {}
}
