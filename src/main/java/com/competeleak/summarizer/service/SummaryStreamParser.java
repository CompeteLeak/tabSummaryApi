package com.competeleak.summarizer.service;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns Claude's streamed plain-text answer into title / summary / key-point pieces as the
 * text arrives, so the client can draw each part live. Claude is asked for this format:
 *
 * <pre>
 * TITLE: a concise title
 * SUMMARY: two or three sentences
 * POINTS:
 * - first point
 * - second point
 * </pre>
 *
 * A line's label can arrive split across chunks ("TI" then "TLE: ..."), so the start of each
 * line is held back only until it can be told apart; after that, text is passed on right away.
 * Text without a label continues the current part, and text before any label counts as summary,
 * so an answer that ignores the format still comes through.
 */
final class SummaryStreamParser {

    /** Receives text as it is parsed. {@code index} is the key point's position, or -1. */
    interface Sink {
        void delta(String field, int index, String text);
    }

    static final String TITLE = "title";
    static final String SUMMARY = "summary";
    static final String POINT = "point";

    private static final String[] LABELS = {"TITLE:", "SUMMARY:", "POINTS:", "KEY POINTS:"};
    private static final String[] BULLETS = {"- ", "* ", "• "};

    private final Sink sink;

    private final StringBuilder title = new StringBuilder();
    private final StringBuilder summary = new StringBuilder();
    private final List<StringBuilder> points = new ArrayList<>();

    private String field = SUMMARY;      // where unlabeled text goes
    private final StringBuilder line = new StringBuilder(); // undecided start of the current line
    private boolean lineDecided;
    private boolean skipSpaces;          // drop the spaces right after a label

    // text waiting to be sent, batched so one chunk becomes one event per part
    private final StringBuilder pending = new StringBuilder();
    private String pendingField;
    private int pendingIndex;

    SummaryStreamParser(Sink sink) {
        this.sink = sink;
    }

    void feed(String chunk) {
        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (c == '\r') {
                continue;
            }
            if (c == '\n') {
                endLine();
            } else if (lineDecided) {
                append(c);
            } else {
                line.append(c);
                tryDecide(false);
            }
        }
        flush();
    }

    /** Call once the stream ends. Returns the complete summary. */
    SummarizeService.SummaryResponse finish() {
        endLine();
        flush();
        List<String> keyPoints = new ArrayList<>();
        for (StringBuilder p : points) {
            String s = p.toString().trim();
            if (!s.isEmpty()) {
                keyPoints.add(s);
            }
        }
        String t = title.toString().trim();
        return new SummarizeService.SummaryResponse(t.isEmpty() ? "Summary" : t, summary.toString().trim(), keyPoints);
    }

    // ── Line handling ─────────────────────────────────────────────────────────

    private void endLine() {
        if (!lineDecided && !line.toString().isBlank()) {
            tryDecide(true);
        }
        line.setLength(0);
        lineDecided = false;
        skipSpaces = false;
    }

    /** Decides what the current line is, if its start is long enough to tell. */
    private void tryDecide(boolean lineEnded) {
        String raw = line.toString();
        String s = raw.stripLeading();
        String upper = s.toUpperCase();

        for (String label : LABELS) {
            if (upper.startsWith(label)) {
                switch (label) {
                    case "TITLE:" -> field = TITLE;
                    case "SUMMARY:" -> field = SUMMARY;
                    default -> field = null; // POINTS: — wait for the first bullet
                }
                decide(s.substring(label.length()), true);
                return;
            }
        }
        for (String bullet : BULLETS) {
            if (s.startsWith(bullet)) {
                points.add(new StringBuilder());
                field = POINT;
                decide(s.substring(bullet.length()), true);
                return;
            }
        }

        if (!lineEnded && couldStillBeLabel(s, upper)) {
            return; // e.g. "TI" or "-": wait for more text
        }

        // plain text: it continues whatever part we are in
        if (field == null) {
            points.add(new StringBuilder()); // text under POINTS: without a bullet
            field = POINT;
        }
        String joiner = currentText().isEmpty() ? "" : " ";
        decide(joiner + s, false);
    }

    private boolean couldStillBeLabel(String s, String upper) {
        if (s.isEmpty()) {
            return true;
        }
        for (String label : LABELS) {
            if (label.startsWith(upper)) {
                return true;
            }
        }
        for (String bullet : BULLETS) {
            if (bullet.startsWith(s)) {
                return true;
            }
        }
        return false;
    }

    private void decide(String rest, boolean afterLabel) {
        lineDecided = true;
        skipSpaces = afterLabel;
        for (int i = 0; i < rest.length(); i++) {
            append(rest.charAt(i));
        }
    }

    // ── Output ────────────────────────────────────────────────────────────────

    private void append(char c) {
        if (field == null) {
            return; // text on the "POINTS:" line itself
        }
        if (skipSpaces) {
            if (c == ' ') {
                return;
            }
            skipSpaces = false;
        }
        int index = POINT.equals(field) ? points.size() - 1 : -1;
        currentBuilder().append(c);

        if (!field.equals(pendingField) || index != pendingIndex) {
            flush();
            pendingField = field;
            pendingIndex = index;
        }
        pending.append(c);
    }

    private void flush() {
        if (!pending.isEmpty()) {
            sink.delta(pendingField, pendingIndex, pending.toString());
            pending.setLength(0);
        }
    }

    private StringBuilder currentBuilder() {
        return switch (field) {
            case TITLE -> title;
            case POINT -> points.get(points.size() - 1);
            default -> summary;
        };
    }

    private String currentText() {
        return field == null ? "" : currentBuilder().toString();
    }
}
