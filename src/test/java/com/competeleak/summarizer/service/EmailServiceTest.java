package com.competeleak.summarizer.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class EmailServiceTest {

    private static final String API_URL = "https://api.brevo.test/v3/smtp/email";
    private static final String SITE = "https://example.test/site";

    private RestClient.Builder builder;
    private MockRestServiceServer server;

    private EmailService service(String apiKey, String from) {
        builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        return new EmailService(builder, API_URL, apiKey, from, "Tab Summarizer", SITE);
    }

    @Test
    void sendsKeyThroughBrevo() {
        EmailService email = service("brevo-key", "support@example.test");
        server.expect(requestTo(API_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("api-key", "brevo-key"))
                .andExpect(jsonPath("$.sender.email").value("support@example.test"))
                .andExpect(jsonPath("$.sender.name").value("Tab Summarizer"))
                .andExpect(jsonPath("$.to[0].email").value("pro@example.com"))
                .andExpect(jsonPath("$.subject").value("Your Tab Summarizer Pro API key"))
                .andExpect(jsonPath("$.textContent").value(org.hamcrest.Matchers.containsString("tsk_abc123")))
                .andExpect(jsonPath("$.htmlContent").value(org.hamcrest.Matchers.containsString("tsk_abc123")))
                .andRespond(withSuccess("{\"messageId\":\"<1@brevo>\"}", MediaType.APPLICATION_JSON));

        email.sendApiKey("pro@example.com", "tsk_abc123");

        server.verify();
    }

    @Test
    void notConfigured_sendsNothing() {
        EmailService email = service("", "");
        assertFalse(email.isConfigured());

        email.sendApiKey("pro@example.com", "tsk_abc123");

        server.verify(); // no requests expected; an unexpected one would fail the test
    }

    @Test
    void missingFromAddress_meansNotConfigured() {
        assertFalse(service("brevo-key", " ").isConfigured());
        assertTrue(service("brevo-key", "support@example.test").isConfigured());
    }

    @Test
    void providerError_isSwallowedNotThrown() {
        EmailService email = service("brevo-key", "support@example.test");
        server.expect(requestTo(API_URL)).andRespond(withServerError());

        assertDoesNotThrow(() -> email.sendApiKey("pro@example.com", "tsk_abc123"));
        server.verify();
    }

    @Test
    void htmlBody_escapesValues() {
        EmailService email = service("k", "f@example.test");
        String html = email.htmlBody("<script>");
        assertFalse(html.contains("<script>"));
        assertTrue(html.contains("&lt;script&gt;"));
    }

    @Test
    void textBody_includesKeyStepsAndSite() {
        String text = service("k", "f@example.test").textBody("tsk_abc123");
        assertTrue(text.contains("tsk_abc123"));
        assertTrue(text.contains("Save Key"));
        assertTrue(text.contains(SITE));
    }

    @Test
    void mask_hidesMostOfTheAddress() {
        assertEquals("ja***@example.com", EmailService.mask("jane.doe@example.com"));
        assertEquals("a***@example.com", EmailService.mask("a@example.com"));
        assertEquals("***", EmailService.mask("not-an-email"));
        assertEquals("(none)", EmailService.mask(null));
    }
}
