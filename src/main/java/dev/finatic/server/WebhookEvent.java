// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.finatic.server.model.FDXSyncSummaryData;
import dev.finatic.server.model.FDXWebhookPayload;
import java.time.OffsetDateTime;
import java.util.Map;

/** A verified webhook delivery. */
public final class WebhookEvent {
  private final String eventId;
  private final String eventType;
  private final OffsetDateTime createdAt;
  private final String environment;
  private final String companyAccountId;
  private final String accountId;
  private final String grantId;
  private final String resourceType;
  private final String resourceId;
  private final Map<String, Object> data;
  private final JsonNode json;
  private final FDXWebhookPayload payload;
  private final FDXSyncSummaryData syncSummary;
  private final byte[] raw;

  WebhookEvent(JsonNode json, OffsetDateTime createdAt, Map<String, Object> data,
      FDXWebhookPayload payload, FDXSyncSummaryData syncSummary, byte[] raw) {
    this.json = json;
    this.eventId = json.get("eventId").asText();
    this.eventType = json.get("eventType").asText();
    this.createdAt = createdAt;
    this.environment = json.get("environment").asText();
    this.companyAccountId = json.get("companyAccountId").asText();
    this.accountId = text(json, "accountId");
    this.grantId = text(json, "grantId");
    JsonNode resource = json.get("resource");
    this.resourceType = text(resource, "resourceType");
    this.resourceId = text(resource, "resourceId");
    this.data = data;
    this.payload = payload;
    this.syncSummary = syncSummary;
    this.raw = raw.clone();
  }

  static String text(JsonNode node, String field) {
    JsonNode v = node == null ? null : node.get(field);
    return v == null || v.isNull() ? null : v.asText();
  }

  /** Deduplicate on this: retries and redeliveries reuse it. */
  public String getEventId() { return eventId; }
  /** May be newer than this SDK; see {@link #isKnownEventType()}. */
  public String getEventType() { return eventType; }
  public OffsetDateTime getCreatedAt() { return createdAt; }
  public String getEnvironment() { return environment; }
  public String getCompanyAccountId() { return companyAccountId; }
  public String getAccountId() { return accountId; }
  public String getGrantId() { return grantId; }
  public String getResourceType() { return resourceType; }
  public String getResourceId() { return resourceId; }
  /** The event data object (empty when absent). */
  public Map<String, Object> getData() { return data; }
  /** The whole body as a JSON tree (keeps fields newer than this SDK). */
  public JsonNode getJson() { return json; }
  /** The generated model; enum fields newer than this SDK read as null. */
  public FDXWebhookPayload getPayload() { return payload; }
  /** Decoded data of grouped-sync events (account.orders.updated / account.transactions.updated), else null. */
  public FDXSyncSummaryData getSyncSummary() { return syncSummary; }
  /** The exact body that was verified. */
  public byte[] getRaw() { return raw.clone(); }

  /** Whether the event type is in this SDK's contract. */
  public boolean isKnownEventType() {
    return WebhookEventTypes.KNOWN.contains(eventType);
  }
}
