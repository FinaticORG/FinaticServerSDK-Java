package dev.finatic.examples;

import dev.finatic.server.FinaticServer;
import dev.finatic.server.PortalOptions;
import dev.finatic.server.Session;
import java.util.List;
import java.util.Map;

/** Smoke test against the Prism mock (mock/run.sh server). CI runs it. */
public final class Smoke {
  public static void main(String[] args) {
    try {
      String base = System.getenv().getOrDefault("FINATIC_BASE_URL", "http://127.0.0.1:4010");
      FinaticServer finatic = FinaticServer.builder("mock-key").baseUrl(base).maxRetries(0).build();
      String token = finatic.getToken();
      Session session = finatic.startSession(null);
      String portalUrl = finatic.getPortalUrl(PortalOptions.builder().mode("dark").build());
      List<Map<String, Object>> accounts = finatic.accounts().listAccounts(null).getSuccess().getData();
      if (!"ott_mock_123".equals(token) || !"sess_mock_123".equals(session.getSessionId())
          || !portalUrl.contains("mode=dark") || accounts.size() != 2) {
        System.out.println("SMOKE FAIL: unexpected values " + token + " " + session.getSessionId() + " " + portalUrl + " " + accounts.size());
        System.exit(1);
      }
      System.out.println("SMOKE OK java");
    } catch (Exception e) {
      System.out.println("SMOKE FAIL: " + e);
      System.exit(1);
    }
  }

  private Smoke() {}
}
