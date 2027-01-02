package com.competeleak.summarizer.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SummaryStreamParserTest {

    private static final String FULL = """
            TITLE: Gothic Architecture
            SUMMARY: A style that emerged in 12th-century France. It spread across Europe.
            POINTS:
            - Pointed arches
            - Flying buttresses
            - Stained glass
            """;

    private record Delta(String field, int index, String text) {}

    private final List<Delta> deltas = new ArrayList<>();
    private final SummaryStreamParser parser = new SummaryStreamParser((f, i, t) -> deltas.add(new Delta(f, i, t)));

    @Test
    void parsesTheWholeAnswerInOneChunk() {
        parser.feed(FULL);
        SummarizeService.SummaryResponse r = parser.finish();

        assertEquals("Gothic Architecture", r.title());
        assertEquals("A style that emerged in 12th-century France. It spread across Europe.", r.summary());
        assertEquals(List.of("Pointed arches", "Flying buttresses", "Stained glass"), r.keyPoints());
    }

    @Test
    void oneCharacterAtATime_givesTheSameResult() {
        for (char c : FULL.toCharArray()) {
            parser.feed(String.valueOf(c));
        }
        SummarizeService.SummaryResponse r = parser.finish();

        assertEquals("Gothic Architecture", r.title());
        assertEquals(List.of("Pointed arches", "Flying buttresses", "Stained glass"), r.keyPoints());
    }

    @Test
    void deltasRebuildEachPart_andLabelsNeverLeakIntoText() {
        for (String chunk : new String[]{"TI", "TLE: Goth", "ic Arch", "itecture\nSUMM", "ARY: Tall ", "walls.\nPOI",
                "NTS:\n- Arch", "es\n-", " Glass\n"}) {
            parser.feed(chunk);
        }
        parser.finish();

        assertEquals("Gothic Architecture", joined("title", -1));
        assertEquals("Tall walls.", joined("summary", -1));
        assertEquals("Arches", joined("point", 0));
        assertEquals("Glass", joined("point", 1));
        assertTrue(deltas.stream().noneMatch(d -> d.text().contains("TITLE") || d.text().contains("POINTS")
                || d.text().contains("- ")));
    }

    @Test
    void titleStreamsBeforeTheLineEnds() {
        parser.feed("TITLE: Goth");
        assertEquals("Goth", joined("title", -1)); // not held back until the newline
    }

    @Test
    void wrappedSummaryLinesAreJoinedWithASpace() {
        parser.feed("TITLE: T\nSUMMARY: First half\nsecond half.\nPOINTS:\n- A\n");
        assertEquals("First half second half.", parser.finish().summary());
    }

    @Test
    void textWithoutAnyLabels_becomesTheSummary() {
        parser.feed("This page is about cathedrals.");
        SummarizeService.SummaryResponse r = parser.finish();

        assertEquals("Summary", r.title());
        assertEquals("This page is about cathedrals.", r.summary());
        assertTrue(r.keyPoints().isEmpty());
    }

    @Test
    void bulletsWithoutAPointsHeader_stillBecomePoints() {
        parser.feed("TITLE: T\nSUMMARY: S\n- One\n* Two\n");
        assertEquals(List.of("One", "Two"), parser.finish().keyPoints());
    }

    @Test
    void lowercaseLabelsAndWindowsLineEndings_work() {
        parser.feed("Title: T\r\nSummary: S\r\nKey points:\r\n- P\r\n");
        SummarizeService.SummaryResponse r = parser.finish();

        assertEquals("T", r.title());
        assertEquals("S", r.summary());
        assertEquals(List.of("P"), r.keyPoints());
    }

    @Test
    void aHyphenatedWordAtTheStartOfALine_isNotABullet() {
        parser.feed("SUMMARY: Start\n-based design.\n");
        assertEquals("Start -based design.", parser.finish().summary());
    }

    private String joined(String field, int index) {
        StringBuilder sb = new StringBuilder();
        deltas.stream().filter(d -> d.field().equals(field) && d.index() == index).forEach(d -> sb.append(d.text()));
        return sb.toString();
    }
}
