package com.competeleak.summarizer.service;

import com.competeleak.summarizer.exception.RateLimitExceededException;
import com.competeleak.summarizer.model.UsageRecord;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UsageRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;


@Service
public class SummarizeService {

    // Claude will only ever see this many characters of page content.
    // ~6000 chars ≈ ~1500 tokens — keeps costs low and stays well within limits.
    private static final int MAX_CONTENT_LENGTH = 6000;

    private static final String SYSTEM_PROMPT = """
            You are a web page summarization assistant.
            The user will provide the raw text content of a web page and its URL.
            Respond with ONLY valid JSON — no markdown, no code blocks, no extra text.
            Use this exact structure:
            {
              "title": "concise descriptive title for the page",
              "summary": "2-3 sentence summary of the main content",
              "keyPoints": ["key point 1", "key point 2", "key point 3"]
            }
            Keep keyPoints to 3-5 items. Be concise and factual.
            """;

    /** Same content as SYSTEM_PROMPT, in a line format that can be shown while it streams. */
    private static final String STREAM_SYSTEM_PROMPT = """
            You are a web page summarization assistant.
            The user will provide the raw text content of a web page and its URL.
            Respond in exactly this plain-text format, with no markdown, no JSON and nothing else:
            TITLE: concise descriptive title for the page
            SUMMARY: 2-3 sentence summary of the main content, on one line
            POINTS:
            - key point
            - key point
            - key point
            Give 3-5 points. Be concise and factual.
            """;

    private final RestClient claudeRestClient;
    private final UsageRepository usageRepository;
    private final ObjectMapper objectMapper;
    private final ClaudeStreamClient claudeStreamClient;

    @Value("${claude.model}")
    private String claudeModel;

    /**
     * Thinking mode sent to Claude. Summaries don't need it, and on newer models (Haiku 5.5,
     * Opus 5.5...) it is ON by default, which costs output tokens and puts a thinking block
     * ahead of the answer. "disabled" works on Haiku 5.5 and Opus 4.6; Sonnet 5.5 rejects it
     * and needs "between_tools"; blank leaves the field out (the model's default).
     */
    @Value("${claude.thinking:disabled}")
    private String thinkingType;

    @Value("${app.free-tier.monthly-limit}")
    private int freeTierLimit;

    public SummarizeService(@Qualifier("claudeRestClient") RestClient claudeRestClient,
                            UsageRepository usageRepository,
                            ObjectMapper objectMapper,
                            ClaudeStreamClient claudeStreamClient) {
        this.claudeRestClient   = claudeRestClient;
        this.usageRepository    = usageRepository;
        this.objectMapper       = objectMapper;
        this.claudeStreamClient = claudeStreamClient;
    }

    public record SummaryResponse(String title, String summary, List<String> keyPoints) {}

    /**
     * Summarizes page content via the Claude API.
     *
     * @param url         the source URL (included in the prompt for context)
     * @param content     raw visible text extracted from the page
     * @param user        authenticated user, or null for anonymous free-tier requests
     * @param clientIp    raw client IP — hashed for anonymous usage tracking
     */
    public SummaryResponse summarize(String url, String content, User user, String clientIp) {
        String billingMonth = YearMonth.now().toString(); // e.g. "2026-04"

        enforceRateLimit(user, clientIp, billingMonth);

        String truncated   = truncate(content);
        String userMessage = "URL: " + url + "\n\nPage content:\n" + truncated;
        String rawResponse = callClaude(userMessage);
        SummaryResponse result = parseClaudeResponse(rawResponse);

        recordUsage(user, clientIp, billingMonth);
        return result;
    }

    // ── Streaming ─────────────────────────────────────────────────────────────

    /** Receives a streamed summary: pieces of text as they arrive, then the finished result. */
    public interface StreamSink {
        /** {@code field} is "title", "summary" or "point"; {@code index} is the point's position, or -1. */
        void delta(String field, int index, String text);

        void done(SummaryResponse result);
    }

    /**
     * Throws RateLimitExceededException if this caller has used up the free tier. The streaming
     * endpoint calls this before it starts the stream, so the client still gets a plain 429.
     */
    public void checkAllowed(User user, String clientIp) {
        enforceRateLimit(user, clientIp, YearMonth.now().toString());
    }

    /**
     * Streams a summary to {@code sink} as Claude writes it. Call {@link #checkAllowed} first.
     * Usage is recorded once Claude has produced text, even if the client leaves early,
     * because by then the request has cost money.
     */
    public void streamSummary(String url, String content, User user, String clientIp, StreamSink sink)
            throws java.io.IOException, InterruptedException {
        String billingMonth = YearMonth.now().toString();
        String userMessage  = "URL: " + url + "\n\nPage content:\n" + truncate(content);

        SummaryStreamParser parser = new SummaryStreamParser(sink::delta);
        boolean[] started = {false};
        try {
            claudeStreamClient.stream(buildStreamRequest(userMessage), text -> {
                started[0] = true;
                parser.feed(text);
            });
        } finally {
            if (started[0]) {
                recordUsage(user, clientIp, billingMonth);
            }
        }
        sink.done(parser.finish());
    }

    // ── Rate limiting ─────────────────────────────────────────────────────────

    private void enforceRateLimit(User user, String clientIp, String billingMonth) {
        if (user != null && user.getTier() == User.Tier.PAID) {
            return; // paid users are never limited
        }

        long usageCount = (user != null)
                ? usageRepository.countByUserAndBillingMonth(user, billingMonth)
                : usageRepository.countByAnonymousIdentifierAndBillingMonth(
                        hashIp(clientIp), billingMonth);

        if (usageCount >= freeTierLimit) {
            throw new RateLimitExceededException(freeTierLimit);
        }
    }

    // ── Claude API call ───────────────────────────────────────────────────────

    // Typed records for the Claude Messages API — avoids raw Map and null-safety warnings
    record ClaudeMessage(String role, String content) {}
    @JsonInclude(JsonInclude.Include.NON_NULL) // omit "thinking" entirely when not configured
    record ClaudeRequest(String model, int max_tokens, String system, List<ClaudeMessage> messages,
                         Map<String, String> thinking, Boolean stream) {}

    ClaudeRequest buildRequest(String userMessage) {
        return request(SYSTEM_PROMPT, userMessage, null);
    }

    ClaudeRequest buildStreamRequest(String userMessage) {
        return request(STREAM_SYSTEM_PROMPT, userMessage, Boolean.TRUE);
    }

    private ClaudeRequest request(String system, String userMessage, Boolean stream) {
        String type = thinkingType == null ? "" : thinkingType.trim();
        return new ClaudeRequest(
                claudeModel,
                1024,
                system,
                List.of(new ClaudeMessage("user", userMessage)),
                type.isEmpty() ? null : Map.of("type", type),
                stream
        );
    }

    private String callClaude(String userMessage) {
        String responseBody = claudeRestClient.post()
                .body(buildRequest(userMessage))
                .retrieve()
                .body(String.class);
        return extractText(responseBody);
    }

    /**
     * Returns the answer text from a Messages API response. Reads blocks by type instead of
     * taking content[0]: newer models can put a "thinking" block first, which has no answer text.
     */
    String extractText(String responseBody) {
        JsonNode root;
        try {
            root = objectMapper.readTree(responseBody);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse Claude API response", e);
        }

        StringBuilder text = new StringBuilder();
        for (JsonNode block : root.path("content")) {
            if ("text".equals(block.path("type").asText())) {
                text.append(block.path("text").asText());
            }
        }
        if (text.isEmpty()) {
            // e.g. stop_reason "refusal", or "max_tokens" spent before any text
            throw new IllegalStateException("Claude returned no text (stop_reason="
                    + root.path("stop_reason").asText("unknown") + ")");
        }
        return text.toString();
    }

    // ── Response parsing ──────────────────────────────────────────────────────

    private SummaryResponse parseClaudeResponse(String raw) {
        // Strip markdown code fences if Claude wraps the JSON despite instructions
        String json = raw.trim();
        if (json.startsWith("```")) {
            json = json.replaceAll("^```[a-z]*\\n?", "").replaceAll("```$", "").trim();
        }

        try {
            JsonNode node = objectMapper.readTree(json);

            String title   = node.path("title").asText("Untitled");
            String summary = node.path("summary").asText("");

            List<String> keyPoints = new ArrayList<>();
            JsonNode kpNode = node.path("keyPoints");
            if (kpNode.isArray()) {
                kpNode.forEach(kp -> keyPoints.add(kp.asText()));
            }

            return new SummaryResponse(title, summary, keyPoints);
        } catch (Exception e) {
            // Claude returned something unparseable — surface the raw text gracefully
            return new SummaryResponse("Summary", raw, List.of());
        }
    }

    // ── Usage recording ───────────────────────────────────────────────────────

    private void recordUsage(User user, String clientIp, String billingMonth) {
        UsageRecord record = new UsageRecord();
        record.setBillingMonth(billingMonth);

        if (user != null) {
            record.setUser(user);
        } else {
            record.setAnonymousIdentifier(hashIp(clientIp));
        }

        usageRepository.save(record);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String truncate(String content) {
        if (content == null) return "";
        return content.length() > MAX_CONTENT_LENGTH
                ? content.substring(0, MAX_CONTENT_LENGTH)
                : content;
    }

    private String hashIp(String ip) {
        if (ip == null) return "unknown";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(ip.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            return ip; // SHA-256 always available in JDK — this won't happen
        }
    }
}
