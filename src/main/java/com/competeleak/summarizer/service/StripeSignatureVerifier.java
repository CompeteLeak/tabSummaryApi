package com.competeleak.summarizer.service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Verifies the {@code Stripe-Signature} header the way Stripe documents it, without the Stripe SDK.
 *
 * Header format: {@code t=<unix seconds>,v1=<hex hmac>[,v1=<hex hmac>...]}.
 * Stripe signs {@code "<t>.<raw body>"} with HMAC-SHA256 using the endpoint's signing secret
 * ({@code whsec_...}). A signature is accepted if any {@code v1} matches (there are several while
 * a secret is being rolled) and the timestamp is within the tolerance, which blocks replays of old,
 * captured requests.
 */
public final class StripeSignatureVerifier {

    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    private StripeSignatureVerifier() {}

    /**
     * @throws SecurityException     if the header is malformed, too old/new, or no signature matches
     * @throws IllegalStateException if no signing secret is configured (a server problem, not the caller's)
     */
    public static void verify(String payload, String header, String secret, Instant now, Duration tolerance) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("Stripe webhook signing secret is not configured");
        }
        if (header == null || header.isBlank()) {
            throw new SecurityException("Invalid webhook signature");
        }

        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            switch (kv[0]) {
                case "t" -> {
                    try {
                        timestamp = Long.parseLong(kv[1]);
                    } catch (NumberFormatException e) {
                        throw new SecurityException("Invalid webhook signature");
                    }
                }
                case "v1" -> signatures.add(kv[1]);
                default -> { /* v0 (test-mode legacy) and future schemes are ignored */ }
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            throw new SecurityException("Invalid webhook signature");
        }

        long age = Math.abs(now.getEpochSecond() - timestamp);
        if (age > tolerance.getSeconds()) {
            throw new SecurityException("Webhook timestamp outside tolerance");
        }

        byte[] expected = hmacHex(timestamp + "." + payload, secret).getBytes(StandardCharsets.UTF_8);
        for (String candidate : signatures) {
            if (MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.UTF_8))) {
                return;
            }
        }
        throw new SecurityException("Invalid webhook signature");
    }

    /** Exposed for tests, which need to produce valid signatures. */
    public static String hmacHex(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }
}
