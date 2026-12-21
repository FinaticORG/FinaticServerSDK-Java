// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Connect URL options for {@link FinaticServer#getPortalUrl(PortalOptions)}. Build with {@link #builder()}. */
public final class PortalOptions {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  final String theme;
  final Map<String, Object> customTheme;
  final List<String> brokers;
  final String kind;
  final List<String> assetClasses;
  final List<String> assetTypes;
  final List<String> capabilities;
  final List<String> stage;
  final String email;
  final String mode;

  private PortalOptions(Builder b) {
    theme = b.theme;
    customTheme = b.customTheme;
    brokers = b.brokers;
    kind = b.kind;
    assetClasses = b.assetClasses;
    assetTypes = b.assetTypes;
    capabilities = b.capabilities;
    stage = b.stage;
    email = b.email;
    mode = b.mode;
  }

  /** No options. */
  public static PortalOptions none() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builder. */
  public static final class Builder {
    private String theme;
    private Map<String, Object> customTheme;
    private List<String> brokers = List.of();
    private String kind;
    private List<String> assetClasses = List.of();
    private List<String> assetTypes = List.of();
    private List<String> capabilities = List.of();
    private List<String> stage = List.of();
    private String email;
    private String mode;

    /** Preset theme name. */
    public Builder theme(String theme) { this.theme = theme; return this; }
    /** Custom theme, sent as base64 JSON (theme=custom&amp;themeObject=...). */
    public Builder customTheme(Map<String, Object> customTheme) { this.customTheme = customTheme; return this; }
    /** Limit the list to these broker ids. */
    public Builder brokers(List<String> brokers) { this.brokers = List.copyOf(brokers); return this; }
    /** "broker" or "exchange". */
    public Builder kind(String kind) { this.kind = kind; return this; }
    /** Asset classes (AND). */
    public Builder assetClasses(List<String> v) { this.assetClasses = List.copyOf(v); return this; }
    /** Alias of {@link #assetClasses(List)}; both are merged (asset classes first) and de-duplicated. */
    public Builder assetTypes(List<String> v) { this.assetTypes = List.copyOf(v); return this; }
    /** Functional capabilities (AND). */
    public Builder capabilities(List<String> v) { this.capabilities = List.copyOf(v); return this; }
    /** Brokers in any of "production", "beta", "alpha". */
    public Builder stage(List<String> v) { this.stage = List.copyOf(v); return this; }
    /** Prefill the sign-in email. */
    public Builder email(String email) { this.email = email; return this; }
    /** "light" or "dark". */
    public Builder mode(String mode) { this.mode = mode; return this; }
    public PortalOptions build() { return new PortalOptions(this); }
  }

  /**
   * Applies these options to a portal URL returned by the API.
   *
   * @param portalUrl URL from {@code GET /api/v1/session/portal}
   * @return the URL with query parameters set
   * @throws IllegalArgumentException if the URL is not absolute
   */
  public String apply(String portalUrl) {
    URI uri;
    try {
      uri = URI.create(portalUrl);
    } catch (RuntimeException e) {
      // The portal URL is a secret: never put it in the message.
      throw new IllegalArgumentException("finatic: invalid portal URL received from API");
    }
    if (uri.getScheme() == null || uri.getHost() == null) {
      throw new IllegalArgumentException("finatic: invalid portal URL received from API");
    }
    Map<String, String> query = new LinkedHashMap<>();
    if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
      for (String pair : uri.getRawQuery().split("&")) {
        int eq = pair.indexOf('=');
        String k = eq < 0 ? pair : pair.substring(0, eq);
        String v = eq < 0 ? "" : pair.substring(eq + 1);
        query.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
      }
    }
    if (customTheme != null) {
      query.put("theme", "custom");
      query.put("themeObject", base64Json(customTheme));
    } else if (theme != null && !theme.isEmpty()) {
      query.put("theme", theme);
    }
    if (!brokers.isEmpty()) {
      query.put("brokers", base64Json(brokers));
    }
    if (kind != null && !kind.isEmpty()) {
      query.put("type", kind);
    }
    List<String> merged = new ArrayList<>(assetClasses);
    merged.addAll(assetTypes);
    List<String> classes = dedupe(merged);
    if (!classes.isEmpty()) {
      query.put("asset_classes", String.join(",", classes));
    }
    List<String> caps = dedupe(capabilities);
    if (!caps.isEmpty()) {
      query.put("functional_capabilities", String.join(",", caps));
    }
    if (!stage.isEmpty()) {
      query.put("stage", String.join(",", stage));
    }
    if (email != null && !email.isEmpty()) {
      query.put("email", email);
    }
    if (mode != null && !mode.isEmpty()) {
      query.put("mode", mode);
    }
    StringBuilder q = new StringBuilder();
    for (Map.Entry<String, String> e : query.entrySet()) {
      if (q.length() > 0) {
        q.append('&');
      }
      q.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
          .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
    }
    String base = portalUrl;
    int cut = base.indexOf('#');
    String fragment = cut >= 0 ? base.substring(cut) : "";
    base = cut >= 0 ? base.substring(0, cut) : base;
    int qm = base.indexOf('?');
    if (qm >= 0) {
      base = base.substring(0, qm);
    }
    return q.length() == 0 ? base + fragment : base + "?" + q + fragment;
  }

  private static String base64Json(Object value) {
    try {
      return Base64.getEncoder().encodeToString(MAPPER.writeValueAsBytes(value));
    } catch (Exception e) {
      throw new IllegalArgumentException("finatic: cannot encode portal option", e);
    }
  }

  private static List<String> dedupe(List<String> values) {
    LinkedHashSet<String> out = new LinkedHashSet<>();
    for (String v : values) {
      if (v != null && !v.trim().isEmpty()) {
        out.add(v.trim());
      }
    }
    return new ArrayList<>(out);
  }
}
