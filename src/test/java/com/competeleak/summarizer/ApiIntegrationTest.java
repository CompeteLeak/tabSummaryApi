package com.competeleak.summarizer;

import com.competeleak.summarizer.filter.RequestSizeLimitFilter;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Boots the whole application (H2 via the "test" profile) and exercises it over HTTP,
 * through the real filter chain, security config, CORS, validation, and error handling.
 * Claude is never called: these tests stop before the summarizer would reach it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test") // src/test/resources/application-test.properties (committed; no secrets)
class ApiIntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserRepository userRepository;

    // ── Health & exposure ────────────────────────────────────────────────────

    @Test
    void health_isUp() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void sensitiveActuatorEndpoints_areNotExposed() throws Exception {
        for (String path : new String[]{"/actuator/env", "/actuator/beans", "/actuator/configprops",
                "/actuator/heapdump", "/actuator/mappings"}) {
            mvc.perform(get(path)).andExpect(status().isNotFound());
        }
    }

    @Test
    void healthDetails_areHidden() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(jsonPath("$.components").doesNotExist());
    }

    @Test
    void unknownPath_returnsJson404_withoutStackTrace() throws Exception {
        mvc.perform(get("/api/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Not found"))
                .andExpect(content().string(not(containsString("Exception"))));
    }

    // ── CORS ─────────────────────────────────────────────────────────────────

    @Test
    void cors_allowsExtensionOrigin() throws Exception {
        mvc.perform(options("/api/summarize")
                        .header("Origin", "chrome-extension://abcdefghijklmnop")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type,x-api-key"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "chrome-extension://abcdefghijklmnop"));
    }

    @Test
    void cors_allowsLandingPage() throws Exception {
        mvc.perform(options("/api/account/key-request")
                        .header("Origin", "https://competeleak.github.io")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://competeleak.github.io"));
    }

    @Test
    void cors_rejectsPlainHttpOrigin() throws Exception {
        mvc.perform(options("/api/summarize")
                        .header("Origin", "http://evil.example")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isForbidden());
    }

    @Test
    void cors_rejectsDisallowedMethod() throws Exception {
        mvc.perform(options("/api/summarize")
                        .header("Origin", "https://competeleak.github.io")
                        .header("Access-Control-Request-Method", "DELETE"))
                .andExpect(status().isForbidden());
    }

    // ── API key filter ───────────────────────────────────────────────────────

    @Test
    void invalidApiKey_isRejectedBeforeAnyWork() throws Exception {
        mvc.perform(post("/api/summarize")
                        .header("X-Api-Key", "tsk_not-a-real-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com\",\"content\":\"hello\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(containsString("Invalid API key")));
    }

    @Test
    void accountStatus_requiresAKey() throws Exception {
        mvc.perform(get("/api/account/status")).andExpect(status().isUnauthorized());
    }

    @Test
    void accountStatus_withValidKey_showsTierAndUsage() throws Exception {
        User user = new User();
        user.setEmail("status-check@example.com");
        user.setTier(User.Tier.PAID);
        user.setApiKey("tsk_integrationtestkey0001");
        userRepository.save(user);

        mvc.perform(get("/api/account/status").header("X-Api-Key", "tsk_integrationtestkey0001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tier").value("paid"))
                .andExpect(jsonPath("$.usageCount").value(0));
    }

    // ── Input validation & size limits ───────────────────────────────────────

    @Test
    void summarize_missingFields_is400() throws Exception {
        mvc.perform(post("/api/summarize").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void summarize_contentOverLimit_is400() throws Exception {
        String tooLong = "a".repeat(20_001);
        mvc.perform(post("/api/summarize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com\",\"content\":\"" + tooLong + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void summarize_urlOverLimit_is400() throws Exception {
        String longUrl = "https://example.com/" + "a".repeat(2_100);
        mvc.perform(post("/api/summarize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + longUrl + "\",\"content\":\"hello\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void oversizedRequestBody_is413() throws Exception {
        String huge = "a".repeat((int) RequestSizeLimitFilter.MAX_BODY_BYTES + 1);
        mvc.perform(post("/api/summarize").contentType(MediaType.APPLICATION_JSON).content(huge))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error").value("Request too large"));
    }

    @Test
    void malformedJson_is4xx_notServerError() throws Exception {
        mvc.perform(post("/api/summarize").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Malformed request body"));
    }

    @Test
    void wrongContentType_is415() throws Exception {
        mvc.perform(post("/api/summarize").contentType(MediaType.TEXT_PLAIN).content("hello"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void wrongMethod_is405() throws Exception {
        mvc.perform(get("/api/summarize")).andExpect(status().isMethodNotAllowed());
    }

    // ── Key recovery ─────────────────────────────────────────────────────────

    @Test
    void keyRequest_neverReturnsTheKey_evenForPaidUser() throws Exception {
        User user = new User();
        user.setEmail("paid-integration@example.com");
        user.setTier(User.Tier.PAID);
        user.setApiKey("tsk_mustneverleak000000000001");
        userRepository.save(user);

        mvc.perform(post("/api/account/key-request")
                        .header("X-Forwarded-For", "203.0.113.50")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"paid-integration@example.com\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.message").exists())
                .andExpect(content().string(not(containsString("tsk_"))));
    }

    @Test
    void keyRequest_sameResponseForCustomerAndStranger() throws Exception {
        String stranger = mvc.perform(post("/api/account/key-request")
                        .header("X-Forwarded-For", "203.0.113.51")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody-here@example.com\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();

        User user = new User();
        user.setEmail("customer-compare@example.com");
        user.setTier(User.Tier.PAID);
        user.setApiKey("tsk_comparekey00000000000001");
        userRepository.save(user);

        String customer = mvc.perform(post("/api/account/key-request")
                        .header("X-Forwarded-For", "203.0.113.52")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"customer-compare@example.com\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertEquals(stranger, customer);
    }

    @Test
    void keyRequest_invalidEmail_is400() throws Exception {
        mvc.perform(post("/api/account/key-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"not-an-email\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void keyRequest_isRateLimited() throws Exception {
        String body = "{\"email\":\"ratelimit-integration@example.com\"}";
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/account/key-request")
                            .header("X-Forwarded-For", "203.0.113." + (60 + i))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isAccepted());
        }
        mvc.perform(post("/api/account/key-request")
                        .header("X-Forwarded-For", "203.0.113.70")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void oldKeyLookup_isGone() throws Exception {
        mvc.perform(get("/api/account/key-lookup").param("email", "paid-integration@example.com"))
                .andExpect(status().isGone())
                .andExpect(content().string(not(containsString("tsk_"))));
    }

    // ── Webhook ──────────────────────────────────────────────────────────────

    @Test
    void webhook_badSignature_isRejected_andUpgradesNobody() throws Exception {
        String payload = "{\"meta\":{\"event_name\":\"order_created\"},"
                + "\"data\":{\"id\":\"1\",\"attributes\":{\"user_email\":\"attacker@example.com\"}}}";

        mvc.perform(post("/api/webhook/lemon-squeezy")
                        .header("X-Signature", "0000deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest());

        org.junit.jupiter.api.Assertions.assertTrue(
                userRepository.findByEmail("attacker@example.com").isEmpty(),
                "a forged webhook must not create or upgrade a user");
    }

    @Test
    void webhook_missingSignature_isRejected() throws Exception {
        mvc.perform(post("/api/webhook/lemon-squeezy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    // ── Stripe webhook ───────────────────────────────────────────────────────

    private static final String STRIPE_SECRET = "whsec_test_secret"; // application-test.properties

    private static String stripeCheckout(String email) {
        return "{\"id\":\"evt_it\",\"type\":\"checkout.session.completed\",\"data\":{\"object\":{"
                + "\"id\":\"cs_it\",\"payment_status\":\"paid\",\"customer\":\"cus_it\","
                + "\"subscription\":\"sub_it_" + email.hashCode() + "\",\"customer_details\":{\"email\":\"" + email + "\"}}}}";
    }

    private static String stripeSig(String body, String secret) {
        long t = java.time.Instant.now().getEpochSecond();
        return "t=" + t + ",v1=" + com.competeleak.summarizer.service.StripeSignatureVerifier.hmacHex(t + "." + body, secret);
    }

    @Test
    void stripeWebhook_validSignature_createsPaidUser_withoutLeakingKey() throws Exception {
        String body = stripeCheckout("stripe-buyer@example.com");

        mvc.perform(post("/api/webhook/stripe")
                        .header("Stripe-Signature", stripeSig(body, STRIPE_SECRET))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("tsk_"))));

        User user = userRepository.findByEmail("stripe-buyer@example.com").orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals(User.Tier.PAID, user.getTier());
        org.junit.jupiter.api.Assertions.assertEquals("cus_it", user.getStripeCustomerId());
    }

    @Test
    void stripeWebhook_forgedSignature_isRejected_andUpgradesNobody() throws Exception {
        String body = stripeCheckout("stripe-attacker@example.com");

        mvc.perform(post("/api/webhook/stripe")
                        .header("Stripe-Signature", stripeSig(body, "whsec_guessed"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        org.junit.jupiter.api.Assertions.assertTrue(
                userRepository.findByEmail("stripe-attacker@example.com").isEmpty(),
                "a forged Stripe webhook must not create or upgrade a user");
    }

    @Test
    void stripeWebhook_missingSignature_isRejected() throws Exception {
        mvc.perform(post("/api/webhook/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stripeCheckout("stripe-nosig@example.com")))
                .andExpect(status().isBadRequest());
    }
}
