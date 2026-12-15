package dev.finatic.examples;

import dev.finatic.server.ApiException;
import dev.finatic.server.Environment;
import dev.finatic.server.FinaticServer;
import dev.finatic.server.PortalOptions;
import dev.finatic.server.Session;
import dev.finatic.server.model.FDXBrokerPosition;
import dev.finatic.server.model.FDXV1Account;

/** Quick start: mint a token for a Client SDK, start a session, read accounts. FINATIC_API_KEY=fntc_sandbox_... */
public final class Quickstart {
  public static void main(String[] args) throws ApiException {
    FinaticServer finatic = FinaticServer.builder(System.getenv("FINATIC_API_KEY"))
        .environment(Environment.SANDBOX)
        .build();

    // Browser/mobile Client SDKs: hand them this 90-second token, never the API key.
    System.out.println("one-time token: " + finatic.getToken());

    // Redirect flow: start a portal session, then send the user to Connect.
    finatic.startSession(null);
    System.out.println("send the user to: " + finatic.getPortalUrl(PortalOptions.builder().mode("dark").build()));

    // After account.grant.created, start a session for that portal user and read.
    String userId = System.getenv("FINATIC_USER_ID");
    if (userId == null || userId.isEmpty()) {
      return;
    }
    Session session = finatic.startSession(userId);
    if (!session.isAuthenticated()) {
      throw new IllegalStateException("session is " + session.getStatus() + ", not authenticated");
    }
    for (FDXV1Account account : finatic.accounts().listAccounts(null).getSuccess().getData()) {
      String accountId = account.getAccountId();
      System.out.println("account " + accountId);
      for (FDXBrokerPosition position : finatic.iteratePositions(accountId, 0)) {
        System.out.println("  position " + position.getSecurityId() + " " + position.getQuantity());
      }
    }
  }

  private Quickstart() {}
}
