package com.competeleak.summarizer.controller;

import com.competeleak.summarizer.service.StripeWebhookService;
import com.competeleak.summarizer.service.WebhookService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/webhook")
public class WebhookController {

    private final WebhookService webhookService;
    private final StripeWebhookService stripeWebhookService;

    public WebhookController(WebhookService webhookService, StripeWebhookService stripeWebhookService) {
        this.webhookService = webhookService;
        this.stripeWebhookService = stripeWebhookService;
    }

    @PostMapping("/lemon-squeezy")
    public ResponseEntity<Void> handleLemonSqueezy(
            @RequestBody String rawPayload,
            @RequestHeader("X-Signature") String signature) {

        webhookService.processLemonSqueezyEvent(rawPayload, signature);
        return ResponseEntity.ok().build();
    }

    /** Stripe Managed Payments. Verified by the Stripe-Signature header (HMAC over timestamp + body). */
    @PostMapping("/stripe")
    public ResponseEntity<Void> handleStripe(
            @RequestBody String rawPayload,
            @RequestHeader("Stripe-Signature") String signature) {

        stripeWebhookService.processEvent(rawPayload, signature);
        return ResponseEntity.ok().build();
    }
}
