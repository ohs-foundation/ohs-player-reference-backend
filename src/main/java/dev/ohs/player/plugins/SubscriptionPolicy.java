package dev.ohs.player.plugins;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.hl7.fhir.r4.model.Subscription;
import org.jspecify.annotations.Nullable;

/**
 * What a Subscription may ask the server to do, however privileged its creator: notify an
 * allow-listed host over {@code rest-hook}, with no payload (the receiver fetches by id through the
 * gateway) and no headers (which could carry credentials).
 */
final class SubscriptionPolicy {

  private final Set<String> allowedHosts;

  SubscriptionPolicy(Set<String> allowedHosts) {
    this.allowedHosts = allowedHosts;
  }

  /** From a comma-separated host list; {@code null} or blank allows no host. */
  static SubscriptionPolicy parse(@Nullable String hosts) {
    if (hosts == null) {
      return new SubscriptionPolicy(Set.of());
    }
    return new SubscriptionPolicy(
        Arrays.stream(hosts.split(","))
            .map(host -> host.trim().toLowerCase(Locale.ROOT))
            .filter(host -> !host.isEmpty())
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
    String host = hostOf(channel.getEndpoint());
    if (host == null || !allowedHosts.contains(host)) {
      return "channel.endpoint host is not allowed";
    }
    return null;
  }

  private static @Nullable String hostOf(@Nullable String endpoint) {
    if (endpoint == null) {
      return null;
    }
    try {
      URI uri = new URI(endpoint);
      String scheme = uri.getScheme();
      boolean web = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
      return web && uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : null;
    } catch (URISyntaxException e) {
      return null;
    }
  }
}
