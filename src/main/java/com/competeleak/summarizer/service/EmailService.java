package com.competeleak.summarizer.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Map;

/**
 * Sends transactional email through Brevo's HTTPS API.
 *
 * HTTPS, not SMTP, because Railway blocks outbound SMTP ports on the Hobby plan.
 * If BREVO_API_KEY or MAIL_FROM_ADDRESS is missing, sending is skipped with a warning
 * rather than failing startup, so the API still runs (and still never exposes keys).
 */
@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    private final RestClient client;
    private final String apiKey;
    private final String fromAddress;
    private final String fromName;
    private final String websiteUrl;

    public EmailService(RestClient.Builder builder,
                        @Value("${app.email.api-url:https://api.brevo.com/v3/smtp/email}") String apiUrl,
                        @Value("${app.email.brevo-api-key:}") String apiKey,
                        @Value("${app.email.from-address:}") String fromAddress,
                        @Value("${app.email.from-name:Tab Summarizer}") String fromName,
                        @Value("${app.website-url:https://competeleak.github.io/Webpage_Alpha_React/privacy.html}") String websiteUrl) {
        this.client = builder.baseUrl(apiUrl).build();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.fromAddress = fromAddress == null ? "" : fromAddress.trim();
        this.fromName = fromName;
        this.websiteUrl = websiteUrl;
    }

    public boolean isConfigured() {
        return !apiKey.isEmpty() && !fromAddress.isEmpty();
    }

    /**
     * Emails a user their API key. Runs asynchronously so the HTTP response time is the same
     * whether or not an email is actually sent (which would otherwise reveal who is a customer).
     * Never throws: failures are logged.
     */
    @Async
    public void sendApiKey(String toAddress, String userApiKey) {
        if (!isConfigured()) {
            log.warn("Email not configured (set BREVO_API_KEY and MAIL_FROM_ADDRESS); API key email to {} not sent",
                    mask(toAddress));
            return;
        }

        Map<String, Object> body = Map.of(
                "sender", Map.of("name", fromName, "email", fromAddress),
                "to", List.of(Map.of("email", toAddress)),
                "subject", "Your Tab Summarizer Pro API key",
                "textContent", textBody(userApiKey),
                "htmlContent", htmlBody(userApiKey)
        );

        try {
            client.post()
                    .header("api-key", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("API key email sent to {}", mask(toAddress));
        } catch (RestClientException e) {
            log.error("Failed to send API key email to {}: {}", mask(toAddress), e.getMessage());
        }
    }

    String textBody(String userApiKey) {
        return """
                Thanks for going Pro!

                Your API key:

                    %s

                To use it:
                1. Click the Tab Summarizer icon in your browser toolbar.
                2. Click the gear icon (settings).
                3. Paste the key and click Save Key.

                That's it: unlimited summaries.

                Keep this key private. Anyone who has it can use your subscription.
                Didn't request this? You can ignore this email.

                %s
                """.formatted(userApiKey, websiteUrl);
    }

    String htmlBody(String userApiKey) {
        return """
                <div style="font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Arial,sans-serif;font-size:16px;line-height:1.6;color:#2b2622;max-width:520px;">
                  <p style="font-size:20px;font-weight:700;margin:0 0 12px;">Thanks for going Pro!</p>
                  <p style="margin:0 0 8px;">Your API key:</p>
                  <p style="font-family:Consolas,Menlo,monospace;font-size:15px;background:#faf6ef;border:1px solid #ebe3d6;border-radius:8px;padding:12px 14px;word-break:break-all;margin:0 0 18px;">%s</p>
                  <p style="margin:0 0 6px;"><strong>To use it:</strong></p>
                  <ol style="margin:0 0 18px;padding-left:20px;">
                    <li>Click the Tab Summarizer icon in your browser toolbar.</li>
                    <li>Click the &#9881; settings icon.</li>
                    <li>Paste the key and click <strong>Save Key</strong>.</li>
                  </ol>
                  <p style="margin:0 0 18px;">That's it: unlimited summaries.</p>
                  <p style="font-size:14px;color:#8f857b;margin:0;">Keep this key private. Anyone who has it can use your subscription.
                  Didn't request this? You can ignore this email.<br><a href="%s" style="color:#c4552d;">Tab Summarizer</a></p>
                </div>
                """.formatted(escapeHtml(userApiKey), escapeHtml(websiteUrl));
    }

    /** "jane.doe@example.com" becomes "ja***@example.com", so logs never hold full addresses. */
    static String mask(String email) {
        if (email == null) return "(none)";
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        String local = email.substring(0, at);
        return local.substring(0, Math.min(2, local.length())) + "***" + email.substring(at);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
