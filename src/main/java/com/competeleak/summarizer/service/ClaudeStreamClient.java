package com.competeleak.summarizer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Calls the Claude Messages API with {@code "stream": true} and hands each piece of answer
 * text to a callback as it arrives. Uses the JDK's HttpClient, which reads the server-sent
 * event stream line by line, so no extra dependency is needed.
 */
@Component
public class ClaudeStreamClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final ObjectMapper objectMapper;

    @Value("${claude.api.url}")
    private String apiUrl;

    @Value("${claude.api.key}")
    private String apiKey;

    public ClaudeStreamClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Thrown when Claude answers with an HTTP error before streaming starts. */
    public static class ClaudeApiException extends RuntimeException {
        private final int status;

        public ClaudeApiException(int status, String body) {
            super("Claude API returned HTTP " + status + ": " + body);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /**
     * Sends the request and calls {@code onText} for every text delta, in order.
     * Returns when the stream ends. Throws if Claude errors, or ends without any text.
     */
    public void stream(Object requestBody, Consumer<String> onText) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(apiUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .header("content-type", "application/json")
                .header("accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(requestBody)))
                .build();

        HttpResponse<Stream<String>> response = http.send(request, HttpResponse.BodyHandlers.ofLines());
        try (Stream<String> lines = response.body()) {
            if (response.statusCode() != 200) {
                String body = lines.limit(20).collect(Collectors.joining("\n"));
                throw new ClaudeApiException(response.statusCode(), body.length() > 500 ? body.substring(0, 500) : body);
            }
            readEvents(lines.iterator(), onText);
        }
    }

    /** Parses the SSE lines of a Messages API stream. Package-private for tests. */
    void readEvents(Iterator<String> lines, Consumer<String> onText) {
        boolean sawText = false;
        String stopReason = "unknown";

        while (lines.hasNext()) {
            String line = lines.next();
            if (!line.startsWith("data:")) {
                continue; // "event: ..." names and blank separators carry nothing we need
            }
            JsonNode event;
            try {
                event = objectMapper.readTree(line.substring(5).trim());
            } catch (IOException e) {
                continue; // a malformed line should not kill the whole summary
            }

            switch (event.path("type").asText()) {
                case "content_block_delta" -> {
                    JsonNode delta = event.path("delta");
                    // thinking_delta / signature_delta carry no answer text: skip them
                    if ("text_delta".equals(delta.path("type").asText())) {
                        String text = delta.path("text").asText("");
                        if (!text.isEmpty()) {
                            sawText = true;
                            onText.accept(text);
                        }
                    }
                }
                case "message_delta" -> stopReason = event.path("delta").path("stop_reason").asText(stopReason);
                case "error" -> throw new IllegalStateException("Claude stream error: "
                        + event.path("error").path("type").asText("unknown"));
                default -> { /* message_start, content_block_start/stop, ping, message_stop */ }
            }
        }

        if (!sawText) {
            throw new IllegalStateException("Claude returned no text (stop_reason=" + stopReason + ")");
        }
    }
}
