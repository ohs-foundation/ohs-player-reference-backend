package dev.ohs.player.plugins;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.hl7.fhir.r4.model.BackboneElement;
import org.hl7.fhir.r4.model.Base;
import org.hl7.fhir.r4.model.DomainResource;
import org.hl7.fhir.r4.model.Element;
import org.hl7.fhir.r4.model.Property;
import org.hl7.fhir.r4.model.Subscription;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What a Subscription may ask the server to do, however privileged its creator: notify an
 * allow-listed {@code host:port} over {@code rest-hook}, with no payload (the receiver fetches by
 * id through the gateway), no headers (which could carry credentials), and nothing that selects
 * another delivery mode (profiles, extensions, contained resources). Applies only under {@code
 * org_scoped_access}.
 */
final class SubscriptionPolicy {

  private static final Logger logger = LoggerFactory.getLogger(SubscriptionPolicy.class);
  private static final int HTTP_PORT = 80;
  private static final int HTTPS_PORT = 443;

  private final Set<String> allowedEndpoints;

  /** Each entry is a lower-case {@code host:port}. */
  SubscriptionPolicy(Set<String> allowedEndpoints) {
    this.allowedEndpoints = allowedEndpoints;
  }

  /**
   * From a comma-separated list of {@code host:port}; {@code null}, blank and entries without a
   * port allow nothing.
   */
  static SubscriptionPolicy parse(@Nullable String endpoints) {
    if (endpoints == null) {
      return new SubscriptionPolicy(Set.of());
    }
    return new SubscriptionPolicy(
        Arrays.stream(endpoints.split(","))
            .map(entry -> entry.trim().toLowerCase(Locale.ROOT))
            .filter(entry -> !entry.isEmpty())
            .filter(
                entry -> {
                  boolean valid = entry.matches("[^:/@]+:\\d{1,5}");
                  if (!valid) {
                    logger.warn("Ignoring Subscription endpoint {}: expected host:port", entry);
                  }
                  return valid;
                })
            .collect(Collectors.toUnmodifiableSet()));
  }

  /** Why {@code subscription} is refused, or {@code null} if it is allowed. */
  @Nullable String violation(Subscription subscription) {
    Subscription.SubscriptionChannelComponent channel = subscription.getChannel();
    if (channel.getType() != Subscription.SubscriptionChannelType.RESTHOOK) {
      return "channel.type must be rest-hook";
    }
    if (channel.hasPayload()) {
      return "channel.payload must be absent";
    }
    if (channel.hasHeader()) {
      return "channel.header must be absent";
    }
    if (subscription.getMeta().hasProfile()
        || !subscription.getContained().isEmpty()
        || hasAnyExtension(subscription)) {
      return "profiles, extensions and contained resources must be absent";
    }
    if (!isAllowed(channel.getEndpoint())) {
      return "channel.endpoint is not allowed";
    }
    return null;
  }

  private static boolean hasAnyExtension(Base base) {
    if (base instanceof DomainResource
        && (((DomainResource) base).hasExtension()
            || ((DomainResource) base).hasModifierExtension())) {
      return true;
    }
    if (base instanceof Element && ((Element) base).hasExtension()) {
      return true;
    }
    if (base instanceof BackboneElement && ((BackboneElement) base).hasModifierExtension()) {
      return true;
    }
    for (Property property : base.children()) {
      for (Base value : property.getValues()) {
        if (hasAnyExtension(value)) {
          return true;
        }
      }
    }
    return false;
  }

  private boolean isAllowed(@Nullable String endpoint) {
    if (endpoint == null) {
      return false;
    }
    try {
      URI uri = new URI(endpoint);
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      boolean https = scheme.equals("https");
      if ((!https && !scheme.equals("http"))
          || uri.getHost() == null
          || uri.getRawUserInfo() != null
          || uri.getRawFragment() != null) {
        return false;
      }
      int port = uri.getPort() >= 0 ? uri.getPort() : (https ? HTTPS_PORT : HTTP_PORT);
      return allowedEndpoints.contains(uri.getHost().toLowerCase(Locale.ROOT) + ":" + port);
    } catch (URISyntaxException e) {
      return false;
    }
  }
}
