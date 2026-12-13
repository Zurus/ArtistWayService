package com.kinonit.etl.crawl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonlSinkTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String PAYLOAD = "{\"id\":123,\"cast\":[{\"id\":7,\"name\":\"X\"}]}";

    @TempDir
    Path tmp;

    @Test
    void appendWritesSpecLine() throws Exception {
        Path f = tmp.resolve("a.jsonl");
        try (JsonlSink sink = JsonlSink.open(f)) {
            sink.append("movie_credits", "movie/123/credits", 123, "movie",
                    M.readTree(PAYLOAD));
        }
        String line = Files.readString(f).trim();
        Map<String, Object> parsed = JsonlSink.parseLine(line);
        assertEquals("movie_credits", parsed.get("type"));
        assertEquals("movie/123/credits", parsed.get("endpoint"));
        assertEquals(123L, parsed.get("tmdb_id"));
        assertEquals("movie", parsed.get("media_type"));
        // fetched_at — валидный ISO-8601
        Instant.parse((String) parsed.get("fetched_at"));
        assertEquals(123, ((JsonNode) parsed.get("payload")).get("id").asInt());
        assertEquals(7, ((JsonNode) parsed.get("payload")).get("cast").get(0).get("id").asInt());
    }

    @Test
    void appendIsFlushedPerLine() throws Exception {
        Path f = tmp.resolve("b.jsonl");
        JsonlSink sink = JsonlSink.open(f);
        sink.append("discover_movie", "discover/movie?page=1", 0, "movie",
                M.readTree("{\"page\":1}"));
        // без close: строка уже на диске (kill-safe)
        assertEquals(1, Files.readAllLines(f).size());
        sink.close();
    }

    @Test
    void repairTailNoopWhenClean() throws Exception {
        Path f = tmp.resolve("c.jsonl");
        Files.writeString(f, "a\nb\n");
        assertFalse(JsonlSink.repairTail(f));
        assertEquals("a\nb\n", Files.readString(f));
    }

    @Test
    void repairTailCutsBrokenLastLine() throws Exception {
        Path f = tmp.resolve("d.jsonl");
        Files.writeString(f, "a\nb");
        assertTrue(JsonlSink.repairTail(f));
        assertEquals("a\n", Files.readString(f));
    }

    @Test
    void repairTailWholeFileBroken() throws Exception {
        Path f = tmp.resolve("e.jsonl");
        Files.writeString(f, "no-newline-at-all");
        assertTrue(JsonlSink.repairTail(f));
        assertEquals("", Files.readString(f));
    }

    @Test
    void repairTailMissingFile() throws Exception {
        assertFalse(JsonlSink.repairTail(tmp.resolve("nope.jsonl")));
    }

    @Test
    void repairTailLineBiggerThanScanWindow() throws Exception {
        // строка > 8 МБ (окно скана) — луп расширяет окно и находит \n
        Path f = tmp.resolve("big.jsonl");
        byte[] bigLine = new byte[9 * 1024 * 1024];
        java.util.Arrays.fill(bigLine, (byte) 'x');
        bigLine[bigLine.length - 1] = '\n';
        byte[] tail = "trunc".getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[bigLine.length + tail.length];
        System.arraycopy(bigLine, 0, all, 0, bigLine.length);
        System.arraycopy(tail, 0, all, bigLine.length, tail.length);
        Files.write(f, all);
        assertTrue(JsonlSink.repairTail(f));
        byte[] kept = Files.readAllBytes(f);
        assertEquals(bigLine.length, kept.length);
    }
}
