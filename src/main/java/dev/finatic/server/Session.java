// Hand-written (not generated).
package dev.finatic.server;

import dev.finatic.server.model.SessionResponseData;
import dev.finatic.server.model.SessionStatus;

/** Result of {@link FinaticServer#startSession(String)}. */
public final class Session {
  private final String sessionId;
  private final String companyId;
  private final String userId;
  private final SessionStatus status;
  private final boolean authenticated;
  private final boolean providedUserIdRejected;
  private final boolean portalConnectionManagementPending;
  private final SessionResponseData raw;

  Session(SessionResponseData data) {
    this.raw = data;
    this.sessionId = data.getSessionId();
    this.companyId = data.getCompanyId();
    this.status = data.getStatus();
    String user = data.getUserId();
    this.authenticated = status == SessionStatus.ACTIVE && user != null && !user.isEmpty();
    this.userId = authenticated ? user : null;
    this.providedUserIdRejected = Boolean.TRUE.equals(data.getProvidedUserIdRejected());
    this.portalConnectionManagementPending =
        Boolean.TRUE.equals(data.getPortalConnectionManagementPending());
  }

  public String getSessionId() { return sessionId; }
  public String getCompanyId() { return companyId; }
  /** Server-authoritative user id; null unless {@link #isAuthenticated()}. */
  public String getUserId() { return userId; }
  /** Session status; UNKNOWN_DEFAULT_OPEN_API if the API sent a status newer than this SDK. */
  public SessionStatus getStatus() { return status; }
  /** True for an active session carrying the user id. Account reads require it. */
  public boolean isAuthenticated() { return authenticated; }
  public boolean isProvidedUserIdRejected() { return providedUserIdRejected; }
  public boolean isPortalConnectionManagementPending() { return portalConnectionManagementPending; }
  /** The generated response model. */
  public SessionResponseData getRaw() { return raw; }

  @Override
  public String toString() {
    // The session id is a bearer credential: never print it.
    return "Session{sessionId=" + (sessionId == null ? "null" : "[redacted]") + ", status=" + status
        + ", authenticated=" + authenticated + "}";
  }
}
