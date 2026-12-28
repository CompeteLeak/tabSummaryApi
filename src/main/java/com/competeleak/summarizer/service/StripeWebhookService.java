package com.competeleak.summarizer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.Locale;
import java.util.Set;

/**
 * Handles Stripe webhooks (Stripe Managed Payments, replacing Lemon Squeezy before it shuts down
 * on 2027-03-31). Runs alongside {@link WebhookService} until every subscriber has moved.
 *
 * Events handled:
 * <ul>
 *   <li>{@code checkout.session.completed} / {@code checkout.session.async_payment_succeeded}:
 *       a purchase. Creates or upgrades the user to PAID and, the first time, emails their API key.
 *       Managed Payments does not deliver license keys, so this email is the fulfillment.</li>
 *   <li>{@code customer.subscription.created} / {@code .updated}: status changes. Active, trialing
 *       and past_due (Stripe is still retrying the card) keep PAID; canceled, unpaid,
 *       incomplete_expired and paused drop to FREE. Also how migrated subscriptions get linked.</li>
 *   <li>{@code customer.subscription.deleted}: the subscription ended, drop to FREE.</li>
 * </ul>
 * Every handler is idempotent, because Stripe retries and may deliver events out of order.
 */
@Service
public class StripeWebhookService {

    private static final Logger log = LoggerFactory.getLogger(StripeWebhookService.class);

    static final Set<String> PAID_STATUSES = Set.of("active", "trialing", "past_due");
    static final Set<String> ENDED_STATUSES = Set.of("canceled", "unpaid", "incomplete_expired", "paused");
    private static final Set<String> SETTLED_PAYMENT = Set.of("paid", "no_payment_required");

    private final UserService userService;
    private final EmailService emailService;
    private final ObjectMapper objectMapper;
    private final String signingSecret;
    private final Clock clock;

    @Autowired
    public StripeWebhookService(UserService userService,
                                EmailService emailService,
                                ObjectMapper objectMapper,
                                @Value("${stripe.webhook.secret:}") String signingSecret) {
        this(userService, emailService, objectMapper, signingSecret, Clock.systemUTC());
    }

    StripeWebhookService(UserService userService, EmailService emailService, ObjectMapper objectMapper,
                         String signingSecret, Clock clock) {
        this.userService = userService;
        this.emailService = emailService;
        this.objectMapper = objectMapper;
        this.signingSecret = signingSecret == null ? "" : signingSecret.trim();
        this.clock = clock;
    }

    public void processEvent(String rawPayload, String signatureHeader) {
        StripeSignatureVerifier.verify(rawPayload, signatureHeader, signingSecret,
                clock.instant(), StripeSignatureVerifier.DEFAULT_TOLERANCE);

        JsonNode root;
        try {
            root = objectMapper.readTree(rawPayload);
        } catch (Exception e) {
            // Correctly signed but unparseable: nothing a retry would fix.
            log.error("Stripe webhook body is not valid JSON");
            return;
        }

        String type = root.path("type").asText();
        JsonNode object = root.path("data").path("object");
        log.info("Received Stripe event: {} ({})", type, root.path("id").asText());

        switch (type) {
            case "checkout.session.completed",
                 "checkout.session.async_payment_succeeded" -> handleCheckoutCompleted(object);
            case "customer.subscription.created",
                 "customer.subscription.updated" -> handleSubscriptionStatus(object);
            case "customer.subscription.deleted" -> applyStatus(object, false);
            default -> log.info("Unhandled Stripe event: {}", type);
        }
    }

    private void handleCheckoutCompleted(JsonNode session) {
        String paymentStatus = session.path("payment_status").asText();
        if (!SETTLED_PAYMENT.contains(paymentStatus)) {
            // e.g. a bank debit still clearing; async_payment_succeeded will follow.
            log.info("Checkout {} not paid yet (payment_status={}) - waiting", session.path("id").asText(), paymentStatus);
            return;
        }

        String email = text(session.path("customer_details").path("email"));
        if (email == null) email = text(session.path("customer_email"));
        if (email == null) {
            log.warn("Checkout {} has no customer email - cannot create a user", session.path("id").asText());
            return;
        }

        String customerId = text(session.path("customer"));
        String subscriptionId = text(session.path("subscription"));

        UserService.StripeUpgrade result = userService.upgradeFromStripeCheckout(email, customerId, subscriptionId);
        log.info("Upgraded {} to PAID via Stripe (customer {}, subscription {})",
                EmailService.mask(result.user().getEmail()), customerId, subscriptionId);

        if (result.newlyPaid()) {
            emailService.sendApiKey(result.user().getEmail(), result.user().getApiKey());
        }
    }

    private void handleSubscriptionStatus(JsonNode subscription) {
        String status = subscription.path("status").asText().toLowerCase(Locale.ROOT);
        if (PAID_STATUSES.contains(status)) {
            applyStatus(subscription, true);
        } else if (ENDED_STATUSES.contains(status)) {
            applyStatus(subscription, false);
        } else {
            log.info("Stripe subscription {} status '{}' - no change", subscription.path("id").asText(), status);
        }
    }

    private void applyStatus(JsonNode subscription, boolean paid) {
        String subscriptionId = text(subscription.path("id"));
        String customerId = text(subscription.path("customer"));
        if (subscriptionId == null) {
            log.warn("Stripe subscription event without an id - skipping");
            return;
        }

        boolean found = userService.applyStripeSubscriptionStatus(subscriptionId, customerId, paid);
        if (found) {
            log.info("Stripe subscription {} -> {}", subscriptionId, paid ? "PAID" : "FREE");
        } else {
            // Normal when this arrives before checkout.session.completed. For a subscription migrated
            // from Lemon Squeezy, link it using the migration report (Stripe customer id -> user).
            log.warn("Stripe subscription {} (customer {}) matches no user", subscriptionId, customerId);
        }
    }

    private static String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }
}
