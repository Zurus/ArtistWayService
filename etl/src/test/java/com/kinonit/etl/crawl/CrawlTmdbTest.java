package com.kinonit.etl.crawl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CrawlTmdbTest {

    @TempDir
    Path tmp;

    @Test
    void scanFileCountsLinesAndOffset() throws Exception {
        Path f = tmp.resolve("s.jsonl");
        Files.writeString(f, "l1\nl2\nl3");
        long[] r = CrawlTmdb.scanFile(f);
        assertEquals(2, r[0]);           // 2 перевода строки
        assertEquals(6, r[1]);           // после "l2\n"
    }

    @Test
    void scanFileEmpty() throws Exception {
        Path f = tmp.resolve("e.jsonl");
        Files.writeString(f, "");
        long[] r = CrawlTmdb.scanFile(f);
        assertEquals(0, r[0]);
        assertEquals(0, r[1]);
    }

    @Test
    void truncateToLineCuts() throws Exception {
        Path f = tmp.resolve("t.jsonl");
        Files.writeString(f, "l1\nl2\nl3\nl4\n");
        CrawlTmdb.truncateToLine(f, 2);
        assertEquals("l1\nl2\n", Files.readString(f));
    }

    @Test
    void truncateToLineBeyondIsNoop() throws Exception {
        Path f = tmp.resolve("t2.jsonl");
        Files.writeString(f, "l1\nl2\n");
        CrawlTmdb.truncateToLine(f, 10);
        assertEquals("l1\nl2\n", Files.readString(f));
    }

    @Test
    void usageExitCodeIs2() {
        assertEquals(2, CrawlTmdb.run(new String[]{"--bogus"}));
    }

    @Test
    void badLimitGivesExitCode2() {
        assertEquals(2, CrawlTmdb.run(new String[]{"--limit", "x"}));
    }

    @Test
    void negativeLimitGivesExitCode2() {
        assertEquals(2, CrawlTmdb.run(new String[]{"--limit", "-5"}));
    }
}
