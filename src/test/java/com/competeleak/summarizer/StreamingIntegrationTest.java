package com.competeleak.summarizer;

import com.competeleak.summarizer.model.UsageRecord;
import com.competeleak.summarizer.repository.UsageRepository;
import com.competeleak.summarizer.service.ClaudeStreamClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.YearMonth;
import java.util.HexFormat;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The streaming endpoint end to end: real filters, validation, rate limiting and usage
 * recording, with Claude's stream replaced by a scripted one.
 */
@SpringBootTest
// No request logging: it reads the mock response's headers while the stream thread is still
// writing to it, and MockHttpServletResponse isn't thread-safe (ConcurrentModificationException).
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
class StreamingIntegrationTest {

    private static final String BODY = "{\"url\":\"https://example.com\",\"content\":\"Cathedrals and arches.\"}";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UsageRepository usageRepository;

    @MockitoBean
    private ClaudeStreamClient claudeStreamClient;

    @Test
    @SuppressWarnings("unchecked")
    void streamsDeltasThenDone_andRecordsUsage() throws Exception {
        doAnswer(inv -> {
            Consumer<String> onText = inv.getArgument(1);
            onText.accept("TITLE: Goth");
            onText.accept("ic\nSUMMARY: Tall walls.\nPOINTS:\n- Arches\n- Glass\n");
            return null;
        }).when(claudeStreamClient).stream(any(), any(Consumer.class));

        String ip = "10.20.30.1";
        String out = stream(ip);

        assertTrue(out.contains("event:delta"), out);
        assertTrue(out.contains("\"field\":\"title\",\"index\":-1,\"text\":\"Goth\""), out);
        assertTrue(out.contains("\"field\":\"point\",\"index\":1,\"text\":\"Glass\""), out);
        assertTrue(out.contains("event:done"), out);
        assertTrue(out.contains("\"keyPoints\":[\"Arches\",\"Glass\"]"), out);
        assertFalse(out.contains("event:error"), out);
        assertEquals(1, usageRepository.countByAnonymousIdentifierAndBillingMonth(sha256(ip), YearMonth.now().toString()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void claudeFailingMidway_sendsAnErrorEvent_withoutDetails() throws Exception {
        doAnswer(inv -> {
            Consumer<String> onText = inv.getArgument(1);
            onText.accept("TITLE: Half");
            throw new IllegalStateException("Claude stream error: overloaded_error");
        }).when(claudeStreamClient).stream(any(), any(Consumer.class));

        String out = stream("10.20.30.2");

        assertTrue(out.contains("event:error"), out);
        assertTrue(out.contains("The summary failed"), out);
        assertFalse(out.contains("overloaded_error"), out); // internal detail stays in the logs
        assertFalse(out.contains("event:done"), out);
    }

    @Test
    @SuppressWarnings("unchecked")
    void claudeFailingBeforeAnyText_recordsNoUsage() throws Exception {
        doAnswer(inv -> {
            Thread.sleep(30); // like a real round trip, not instant
            throw new ClaudeStreamClient.ClaudeApiException(400, "credit balance too low");
        }).when(claudeStreamClient).stream(any(), any(Consumer.class));

        String ip = "10.20.30.3";
        String out = stream(ip);

        assertTrue(out.contains("event:error"), out);
        assertEquals(0, usageRepository.countByAnonymousIdentifierAndBillingMonth(sha256(ip), YearMonth.now().toString()));
    }

    @Test
    void freeTierUsedUp_isAPlain429_beforeAnyStream() throws Exception {
        String ip = "10.20.30.4";
        String month = YearMonth.now().toString();
        for (int i = 0; i < 30; i++) {
            UsageRecord r = new UsageRecord();
            r.setBillingMonth(month);
            r.setAnonymousIdentifier(sha256(ip));
            usageRepository.save(r);
        }

        mvc.perform(post("/api/summarize/stream").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Forwarded-For", ip).content(BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(request().asyncNotStarted());
    }

    @Test
    void missingFields_isAPlain400() throws Exception {
        mvc.perform(post("/api/summarize/stream").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void cors_allowsTheExtensionToCallTheStream() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options("/api/summarize/stream")
                        .header("Origin", "chrome-extension://abcdefghijklmnop")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type,x-api-key"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "chrome-extension://abcdefghijklmnop"));
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** Posts to the stream endpoint and waits for the stream to finish. */
    private String stream(String ip) throws Exception {
        MvcResult result = mvc.perform(post("/api/summarize/stream").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Forwarded-For", ip).content(BODY))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();

        long deadline = System.currentTimeMillis() + 5000;
        String out = "";
        while (System.currentTimeMillis() < deadline) {
            out = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (finalEventComplete(out)) {
                return out;
            }
            Thread.sleep(20);
        }
        fail("stream did not finish: " + out);
        return out;
    }

    /**
     * True once the closing "done" or "error" event has been written in full. The event name,
     * its data and the blank line after it can reach the response in separate writes, so
     * seeing "event:done" alone isn't enough (that raced on slower CI machines).
     */
    private static boolean finalEventComplete(String out) {
        int at = Math.max(out.lastIndexOf("event:done"), out.lastIndexOf("event:error"));
        if (at < 0) {
            return false;
        }
        String last = out.substring(at);
        return last.contains("data:{") && last.endsWith("}\n\n");
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }
}
