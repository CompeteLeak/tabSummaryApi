package com.competeleak.summarizer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ClaudeStreamClientTest {

    private final ClaudeStreamClient client = new ClaudeStreamClient(new ObjectMapper());

    @Test
    void passesOnTextDeltasInOrder_andSkipsThinking() {
        List<String> lines = List.of(
                "event: message_start",
                "data: {\"type\":\"message_start\",\"message\":{}}",
                "",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\"}}",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"hmm\"}}",
                "data: {\"type\":\"ping\"}",
                "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"TITLE: \"}}",
                "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"Gothic\"}}",
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}",
                "data: {\"type\":\"message_stop\"}");

        List<String> got = new ArrayList<>();
        client.readEvents(lines.iterator(), got::add);

        assertEquals(List.of("TITLE: ", "Gothic"), got);
    }

    @Test
    void errorEventMidStream_throws() {
        List<String> lines = List.of(
                "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hi\"}}",
                "event: error",
                "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.readEvents(lines.iterator(), t -> { }));
        assertTrue(e.getMessage().contains("overloaded_error"));
    }

    @Test
    void streamWithNoText_throwsWithTheStopReason() {
        List<String> lines = List.of(
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"}}",
                "data: {\"type\":\"message_stop\"}");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.readEvents(lines.iterator(), t -> { }));
        assertTrue(e.getMessage().contains("refusal"));
    }

    @Test
    void malformedLinesAreIgnored() {
        List<String> lines = List.of(
                "data: {not json",
                "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}");

        List<String> got = new ArrayList<>();
        client.readEvents(lines.iterator(), got::add);
        assertEquals(List.of("ok"), got);
    }
}
