package com.competeleak.summarizer.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class StripeSignatureVerifierTest {

    private static final String SECRET = "whsec_unit";
    private static final String BODY = "{\"id\":\"evt_1\",\"type\":\"checkout.session.completed\"}";
    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");
    private static final Duration TOL = StripeSignatureVerifier.DEFAULT_TOLERANCE;

    private static String header(long t, String body, String secret) {
        return "t=" + t + ",v1=" + StripeSignatureVerifier.hmacHex(t + "." + body, secret);
    }

    @Test
    void validSignature_passes() {
        assertDoesNotThrow(() -> StripeSignatureVerifier.verify(
                BODY, header(NOW.getEpochSecond(), BODY, SECRET), SECRET, NOW, TOL));
    }

    @Test
    void wrongSecret_isRejected() {
        assertThrows(SecurityException.class, () -> StripeSignatureVerifier.verify(
                BODY, header(NOW.getEpochSecond(), BODY, "whsec_other"), SECRET, NOW, TOL));
    }

    @Test
    void tamperedBody_isRejected() {
        String h = header(NOW.getEpochSecond(), BODY, SECRET);
        assertThrows(SecurityException.class, () -> StripeSignatureVerifier.verify(
                BODY.replace("evt_1", "evt_2"), h, SECRET, NOW, TOL));
    }

    @Test
    void oldTimestamp_isRejected_evenWithValidSignature() {
        long sixMinutesAgo = NOW.minusSeconds(360).getEpochSecond();
        assertThrows(SecurityException.class, () -> StripeSignatureVerifier.verify(
                BODY, header(sixMinutesAgo, BODY, SECRET), SECRET, NOW, TOL));
    }

    @Test
    void futureTimestamp_beyondTolerance_isRejected() {
        long inSixMinutes = NOW.plusSeconds(360).getEpochSecond();
        assertThrows(SecurityException.class, () -> StripeSignatureVerifier.verify(
                BODY, header(inSixMinutes, BODY, SECRET), SECRET, NOW, TOL));
    }

    @Test
    void oneOfSeveralV1Signatures_matching_passes() {
        long t = NOW.getEpochSecond();
        String h = "t=" + t + ",v1=" + "0".repeat(64) + ",v1="
                + StripeSignatureVerifier.hmacHex(t + "." + BODY, SECRET) + ",v0=ignored";
        assertDoesNotThrow(() -> StripeSignatureVerifier.verify(BODY, h, SECRET, NOW, TOL));
    }

    @Test
    void malformedHeaders_areRejected() {
        for (String bad : new String[]{"", "garbage", "t=abc,v1=00", "v1=00", "t=" + NOW.getEpochSecond()}) {
            assertThrows(SecurityException.class,
                    () -> StripeSignatureVerifier.verify(BODY, bad, SECRET, NOW, TOL), "header: " + bad);
        }
        assertThrows(SecurityException.class, () -> StripeSignatureVerifier.verify(BODY, null, SECRET, NOW, TOL));
    }

    @Test
    void missingSecret_isAServerError_notAcceptance() {
        String h = header(NOW.getEpochSecond(), BODY, "whsec_anything");
        assertThrows(IllegalStateException.class, () -> StripeSignatureVerifier.verify(BODY, h, "", NOW, TOL));
        assertThrows(IllegalStateException.class, () -> StripeSignatureVerifier.verify(BODY, h, null, NOW, TOL));
    }
}
