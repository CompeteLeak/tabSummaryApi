package com.competeleak.summarizer.controller;

import com.competeleak.summarizer.filter.ApiKeyAuthFilter;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.service.SummarizeService;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/api")
public class SummarizeController {

    private static final Logger log = LoggerFactory.getLogger(SummarizeController.class);

    /** How long a streamed summary may take before the connection is closed. */
    private static final long STREAM_TIMEOUT_MS = 120_000;

    private final SummarizeService summarizeService;

    /**
     * Each stream holds a thread while Claude writes (a few seconds, up to the timeout).
     * A private, bounded pool: past 32 at once, new streams get a 503 instead of queueing.
     * Kept out of the Spring context so it doesn't replace the executor @Async emails use.
     */
    private final ExecutorService streamPool = new ThreadPoolExecutor(
            2, 32, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), daemonThreads());

    public SummarizeController(SummarizeService summarizeService) {
        this.summarizeService = summarizeService;
    }

    /** Limits are well above what the extension sends (8,000 chars of text) and block oversized abuse. */
    public record SummarizeRequest(@NotBlank @Size(max = 2048) String url,
                                   @NotBlank @Size(max = 20_000) String content) {}

    @PostMapping("/summarize")
    public ResponseEntity<SummarizeService.SummaryResponse> summarize(
            @Valid @RequestBody SummarizeRequest request,
            HttpServletRequest httpRequest) {

        User user = (User) httpRequest.getAttribute(ApiKeyAuthFilter.USER_ATTRIBUTE);
        SummarizeService.SummaryResponse response = summarizeService.summarize(
                request.url(), request.content(), user, clientIp(httpRequest));
        return ResponseEntity.ok(response);
    }

    /**
     * Same as /summarize, but streams the answer as server-sent events while Claude writes it:
     * <ul>
     *   <li>{@code event: delta}, {@code data: {"field":"title|summary|point","index":n,"text":"..."}}, many times</li>
     *   <li>{@code event: done}, {@code data: {"title":...,"summary":...,"keyPoints":[...]}}, once at the end</li>
     *   <li>{@code event: error}, {@code data: {"message":"..."}}, instead of done if it fails midway</li>
     * </ul>
     * Problems found before streaming starts (bad input, free tier used up) return the same plain
     * JSON errors as /summarize (400, 429), so the client can handle both endpoints the same way.
     */
    @PostMapping("/summarize/stream")
    public ResponseEntity<SseEmitter> summarizeStream(
            @Valid @RequestBody SummarizeRequest request,
            HttpServletRequest httpRequest) {

        User user = (User) httpRequest.getAttribute(ApiKeyAuthFilter.USER_ATTRIBUTE);
        String ip = clientIp(httpRequest);
        summarizeService.checkAllowed(user, ip); // 429 now, as plain JSON, before any stream

        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));

        SummarizeService.StreamSink sink = new SummarizeService.StreamSink() {
            @Override
            public void delta(String field, int index, String text) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("field", field);
                data.put("index", index);
                data.put("text", text);
                send(emitter, closed, "delta", data);
            }

            @Override
            public void done(SummarizeService.SummaryResponse result) {
                send(emitter, closed, "done", result);
            }
        };

        try {
            streamPool.execute(() -> run(request, user, ip, emitter, closed, sink));
        } catch (RejectedExecutionException e) {
            log.warn("Stream pool full; rejecting summary stream");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-cache")
                .header("X-Accel-Buffering", "no") // tell proxies not to hold the stream back
                .body(emitter);
    }

    private void run(SummarizeRequest request, User user, String ip, SseEmitter emitter,
                     AtomicBoolean closed, SummarizeService.StreamSink sink) {
        try {
            summarizeService.streamSummary(request.url(), request.content(), user, ip, sink);
            emitter.complete();
        } catch (ClientGoneException e) {
            log.debug("Client left during a summary stream");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (Exception e) {
            log.error("Summary stream failed", e);
            try {
                send(emitter, closed, "error", Map.of("message", "The summary failed. Please try again."));
                emitter.complete();
            } catch (ClientGoneException ignored) {
                // nobody left to tell
            }
        }
    }

    /** Thrown from inside the stream when the client has gone, to stop reading from Claude. */
    private static final class ClientGoneException extends RuntimeException {
        ClientGoneException(Throwable cause) {
            super(cause);
        }
    }

    private static void send(SseEmitter emitter, AtomicBoolean closed, String name, Object data) {
        if (closed.get()) {
            throw new ClientGoneException(null);
        }
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            closed.set(true);
            throw new ClientGoneException(e instanceof IOException io ? new UncheckedIOException(io) : e);
        }
    }

    private static String clientIp(HttpServletRequest httpRequest) {
        String forwarded = httpRequest.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : httpRequest.getRemoteAddr();
    }

    private static java.util.concurrent.ThreadFactory daemonThreads() {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, "summary-stream-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    @PreDestroy
    void shutdown() {
        streamPool.shutdownNow();
    }
}
