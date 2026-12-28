package com.competeleak.summarizer.service;

import com.competeleak.summarizer.model.User;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StripeWebhookServiceTest {

    private static final String SECRET = "whsec_unit";
    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");

    @Mock private UserService userService;
    @Mock private EmailService emailService;

    private StripeWebhookService service;

    @BeforeEach
    void setUp() {
        service = new StripeWebhookService(userService, emailService, new ObjectMapper(), SECRET,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void deliver(String body) {
        long t = NOW.getEpochSecond();
        service.processEvent(body, "t=" + t + ",v1=" + StripeSignatureVerifier.hmacHex(t + "." + body, SECRET));
    }

    private static String checkout(String paymentStatus, String email) {
        String details = email == null ? "null" : "{\"email\":\"" + email + "\"}";
        return """
                {"id":"evt_1","type":"checkout.session.completed","data":{"object":{
                  "id":"cs_1","mode":"subscription","payment_status":"%s",
                  "customer":"cus_1","subscription":"sub_1","customer_details":%s}}}
                """.formatted(paymentStatus, details);
    }

    private static String subscription(String type, String status) {
        return """
                {"id":"evt_2","type":"%s","data":{"object":{"id":"sub_1","customer":"cus_1","status":"%s"}}}
                """.formatted(type, status);
    }

    private static User paidUser() {
        User u = new User();
        u.setEmail("buyer@example.com");
        u.setApiKey("tsk_abc");
        u.setTier(User.Tier.PAID);
        return u;
    }

    // ── checkout ─────────────────────────────────────────────────────────────

    @Test
    void paidCheckout_upgradesUser_andEmailsKeyOnce() {
        when(userService.upgradeFromStripeCheckout("buyer@example.com", "cus_1", "sub_1"))
                .thenReturn(new UserService.StripeUpgrade(paidUser(), true));

        deliver(checkout("paid", "buyer@example.com"));

        verify(emailService).sendApiKey("buyer@example.com", "tsk_abc");
    }

    @Test
    void retriedCheckout_forAlreadyPaidUser_doesNotEmailAgain() {
        when(userService.upgradeFromStripeCheckout(any(), any(), any()))
                .thenReturn(new UserService.StripeUpgrade(paidUser(), false));

        deliver(checkout("paid", "buyer@example.com"));

        verify(emailService, never()).sendApiKey(any(), any());
    }

    @Test
    void unpaidCheckout_doesNothingYet() {
        deliver(checkout("unpaid", "buyer@example.com"));

        verifyNoInteractions(userService, emailService);
    }

    @Test
    void asyncPaymentSucceeded_upgrades() {
        when(userService.upgradeFromStripeCheckout(any(), any(), any()))
                .thenReturn(new UserService.StripeUpgrade(paidUser(), true));

        deliver(checkout("paid", "buyer@example.com").replace("checkout.session.completed",
                "checkout.session.async_payment_succeeded"));

        verify(userService).upgradeFromStripeCheckout("buyer@example.com", "cus_1", "sub_1");
    }

    @Test
    void checkoutWithoutEmail_isSkipped() {
        deliver(checkout("paid", null));

        verifyNoInteractions(userService, emailService);
    }

    @Test
    void checkout_fallsBackToCustomerEmailField() {
        when(userService.upgradeFromStripeCheckout(any(), any(), any()))
                .thenReturn(new UserService.StripeUpgrade(paidUser(), true));
        String body = """
                {"id":"evt_1","type":"checkout.session.completed","data":{"object":{
                  "id":"cs_1","payment_status":"paid","customer":"cus_1","subscription":"sub_1",
                  "customer_email":"fallback@example.com"}}}
                """;

        deliver(body);

        verify(userService).upgradeFromStripeCheckout("fallback@example.com", "cus_1", "sub_1");
    }

    // ── subscription lifecycle ───────────────────────────────────────────────

    @Test
    void subscriptionDeleted_downgrades() {
        deliver(subscription("customer.subscription.deleted", "canceled"));

        verify(userService).applyStripeSubscriptionStatus("sub_1", "cus_1", false);
    }

    @Test
    void subscriptionUpdated_toEndedStatuses_downgrades() {
        for (String status : new String[]{"canceled", "unpaid", "incomplete_expired", "paused"}) {
            clearInvocations(userService);
            deliver(subscription("customer.subscription.updated", status));
            verify(userService).applyStripeSubscriptionStatus("sub_1", "cus_1", false);
        }
    }

    @Test
    void subscriptionUpdated_activeOrPastDue_keepsPaid() {
        for (String status : new String[]{"active", "trialing", "past_due"}) {
            clearInvocations(userService);
            deliver(subscription("customer.subscription.updated", status));
            verify(userService).applyStripeSubscriptionStatus("sub_1", "cus_1", true);
        }
    }

    @Test
    void subscriptionCreated_linksMigratedSubscription() {
        deliver(subscription("customer.subscription.created", "active"));

        verify(userService).applyStripeSubscriptionStatus("sub_1", "cus_1", true);
    }

    @Test
    void incompleteSubscription_changesNothing() {
        deliver(subscription("customer.subscription.updated", "incomplete"));

        verifyNoInteractions(userService);
    }

    @Test
    void unknownEvent_isIgnored() {
        deliver("{\"id\":\"evt_3\",\"type\":\"invoice.paid\",\"data\":{\"object\":{}}}");

        verifyNoInteractions(userService, emailService);
    }

    // ── security ─────────────────────────────────────────────────────────────

    @Test
    void forgedEvent_isRejected_beforeAnythingHappens() {
        String body = checkout("paid", "attacker@example.com");
        long t = NOW.getEpochSecond();
        String forged = "t=" + t + ",v1=" + StripeSignatureVerifier.hmacHex(t + "." + body, "whsec_guess");

        assertThrows(SecurityException.class, () -> service.processEvent(body, forged));
        verifyNoInteractions(userService, emailService);
    }
}
