package dev.ohs.player.plugins;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.StringType;
import org.hl7.fhir.r4.model.Subscription;
import org.junit.jupiter.api.Test;

class SubscriptionPolicyTest {

  private static final SubscriptionPolicy POLICY =
      SubscriptionPolicy.parse("hook.example:8080, Hooks.Example:443,noport.example");

  @Test
  void idOnlyRestHookToAListedHostAndPortIsAllowed() {
    assertAllowed("http://hook.example:8080/hook");
    assertAllowed("HTTP://HOOK.EXAMPLE:8080/hook");
    assertAllowed("https://hooks.example/hook");
  }

  @Test
  void endpointTricksAreRefused() {
    assertRefused("http://hook.example:8080@evil.example/hook");
    assertRefused("http://user@hook.example:8080/hook");
    assertRefused("http://evil.example#@hook.example:8080/");
    assertRefused("http://hook.example:8080/hook#frag");
    assertRefused("http://hook.example.evil.example:8080/hook");
    assertRefused("http://evilhook.example:8080/hook");
    assertRefused("http://hook.example.:8080/hook");
    assertRefused("http://[::1]:8080/hook");
    assertRefused("hook.example:8080/hook");
    assertRefused("ftp://hook.example:8080/hook");
    assertRefused("http://hook.example:2375/hook");
    assertRefused("http://hook.example/hook");
    assertRefused("http://noport.example/hook");
    assertRefused("http://noport.example:80/hook");
  }

  @Test
  void anEmptyOrUnsetListAllowsNothing() {
    for (String hosts : new String[] {null, "", " , "}) {
      Subscription subscription = subscriptionTo("http://hook.example:8080/hook");
      assertNotNull(SubscriptionPolicy.parse(hosts).violation(subscription));
    }
  }

  @Test
  void deliveryModeFieldsAreRefused() {
    Subscription payload = subscriptionTo("http://hook.example:8080/hook");
    payload.getChannel().setPayload("application/fhir+json");
    assertNotNull(POLICY.violation(payload));

    Subscription header = subscriptionTo("http://hook.example:8080/hook");
    header.getChannel().addHeader("Authorization: x");
    assertNotNull(POLICY.violation(header));

    Subscription profile = subscriptionTo("http://hook.example:8080/hook");
    profile
        .getMeta()
        .addProfile(
            "http://hl7.org/fhir/uv/subscriptions-backport/StructureDefinition/backport-subscription");
    assertNotNull(POLICY.violation(profile));

    Subscription channelExtension = subscriptionTo("http://hook.example:8080/hook");
    channelExtension.getChannel().addExtension("http://example.org/x", new StringType("y"));
    assertNotNull(POLICY.violation(channelExtension));

    Subscription extension = subscriptionTo("http://hook.example:8080/hook");
    extension.addExtension("http://example.org/x", new StringType("y"));
    assertNotNull(POLICY.violation(extension));

    Subscription contained = subscriptionTo("http://hook.example:8080/hook");
    contained.addContained(new Patient());
    assertNotNull(POLICY.violation(contained));

    Subscription statusExtension = subscriptionTo("http://hook.example:8080/hook");
    statusExtension.getStatusElement().addExtension("http://example.org/x", new StringType("y"));
    assertNotNull(POLICY.violation(statusExtension));

    Subscription criteriaExtension = subscriptionTo("http://hook.example:8080/hook");
    criteriaExtension
        .getCriteriaElement()
        .addExtension("http://example.org/x", new StringType("y"));
    assertNotNull(POLICY.violation(criteriaExtension));

    Subscription typeExtension = subscriptionTo("http://hook.example:8080/hook");
    typeExtension
        .getChannel()
        .getTypeElement()
        .addExtension("http://example.org/x", new StringType("y"));
    assertNotNull(POLICY.violation(typeExtension));

    Subscription other = subscriptionTo("http://hook.example:8080/hook");
    other.getChannel().setType(Subscription.SubscriptionChannelType.EMAIL);
    assertNotNull(POLICY.violation(other));
  }

  private static void assertAllowed(String endpoint) {
    assertNull(POLICY.violation(subscriptionTo(endpoint)), endpoint);
  }

  private static void assertRefused(String endpoint) {
    assertNotNull(POLICY.violation(subscriptionTo(endpoint)), endpoint);
  }

  private static Subscription subscriptionTo(String endpoint) {
    Subscription subscription = new Subscription();
    subscription
        .getChannel()
        .setType(Subscription.SubscriptionChannelType.RESTHOOK)
        .setEndpoint(endpoint);
    return subscription;
  }
}
