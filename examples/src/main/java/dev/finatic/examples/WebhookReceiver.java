package dev.finatic.examples;

import com.sun.net.httpserver.HttpServer;
import dev.finatic.server.WebhookEvent;
import dev.finatic.server.WebhookVerificationException;
import dev.finatic.server.Webhooks;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Webhook receiver: verify the signature and replay window, dedupe on eventId. FINATIC_WEBHOOK_SECRET=... */
public final class WebhookReceiver {
  public static void main(String[] args) throws Exception {
    String secret = System.getenv("FINATIC_WEBHOOK_SECRET");
    Set<String> seen = ConcurrentHashMap.newKeySet(); // use a durable store in production
    HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
    server.createContext("/webhooks/finatic", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes(); // the raw bytes, before any JSON parsing
      int status = 200;
      String reply = "ok";
      try {
        WebhookEvent event = Webhooks.verify(body, exchange.getRequestHeaders(), secret);
        if (seen.add(event.getEventId())) {
          System.out.println(event.getEventType() + " " + event.getEventId());
          if (event.getSyncSummary() != null) {
            System.out.println("  batch " + event.getSyncSummary().getBatchId() + " -> "
                + event.getSyncSummary().getResult().getResourceUrl());
          }
        }
      } catch (WebhookVerificationException e) {
        status = 400;
        reply = e.getReason();
      }
      byte[] out = reply.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, out.length);
      exchange.getResponseBody().write(out);
      exchange.close();
    });
    server.start();
    System.out.println("listening on :8080/webhooks/finatic");
  }

  private WebhookReceiver() {}
}
