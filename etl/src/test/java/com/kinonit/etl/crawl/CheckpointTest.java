package com.kinonit.etl.crawl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheckpointTest {

    @TempDir
    Path tmp;

    @Test
    void roundtripBulk() throws Exception {
        Path out = tmp.resolve("x.jsonl");
        Checkpoint c = Checkpoint.fresh("bulk", 42);
        assertEquals(Checkpoint.DISCOVER_MOVIE, c.phase());
        c.setPage(7);
        c.setLastId(123);
        c.bumpLines();
        c.bumpLines();
        c.bumpLines();
        c.recordRequest(true, false);
        c.recordRequest(false, true);
        c.add429();
        c.save(out);

        Checkpoint l = Checkpoint.load(out);
        assertEquals("bulk", l.mode());
        assertEquals(Checkpoint.DISCOVER_MOVIE, l.phase());
        assertEquals(7, l.page());
        assertEquals(123, l.lastId());
        assertEquals(42, l.limit());
        assertEquals(3, l.lines());
        assertEquals(2, l.requests());
        assertEquals(1, l.ok());
        assertEquals(1, l.missing404());
        assertEquals(1, l.retry429());
        assertFalse(l.isDone());
    }

    @Test
    void freshDevSubsetStartsFromPoolPersons() {
        Checkpoint c = Checkpoint.fresh("dev_subset", 0);
        assertEquals(Checkpoint.POOL_PERSONS, c.phase());
    }

    @Test
    void readIdsSortDedupAndFilter() throws Exception {
        Path out = tmp.resolve("y.jsonl");
        Checkpoint.appendId(out, "movie", 3);
        Checkpoint.appendId(out, "movie", 1);
        Checkpoint.appendId(out, "tv", 2);
        Checkpoint.appendId(out, "movie", 3); // дубль
        Checkpoint.appendId(out, "tv", 10);
        assertEquals(List.of(1L, 3L), Checkpoint.readIds(out, "movie"));
        assertEquals(List.of(2L, 10L), Checkpoint.readIds(out, "tv"));
        assertTrue(Checkpoint.readIds(out, "person").isEmpty());
    }

    @Test
    void readIdsToleratesBrokenTailLine() throws Exception {
        Path out = tmp.resolve("z.jsonl");
        Checkpoint.appendId(out, "movie", 5);
        Files.writeString(Checkpoint.idsFile(out), "mov",
                java.nio.file.StandardOpenOption.APPEND); // обрыв строки (kill)
        assertEquals(List.of(5L), Checkpoint.readIds(out, "movie"));
    }

    @Test
    void saveIsAtomicSidecarPath() throws Exception {
        Path out = tmp.resolve("deep/dir/a.jsonl");
        Files.createDirectories(out.getParent());
        Checkpoint c = Checkpoint.fresh("bulk", 0);
        c.save(out);
        assertEquals(tmp.resolve("deep/dir/a.jsonl.ckpt.json"), Checkpoint.ckptFile(out));
        assertTrue(Files.exists(Checkpoint.ckptFile(out)));
        assertFalse(Files.exists(Checkpoint.ckptFile(out).resolveSibling(
                Checkpoint.ckptFile(out).getFileName() + ".tmp")));
    }

    /**
     * page/lastId — общее состояние на чекпоинт: при смене фазы они
     * обнуляются, иначе credits_tv начался бы с последнего MOVIE-id
     * и discover_tv — со страницы после movie (баг смоука 2026-12-15).
     */
    @Test
    void setPhaseResetsPageAndLastId() {
        Checkpoint c = Checkpoint.fresh("bulk", 0);
        c.setPage(10);
        c.setLastId(1796104);
        c.setPhase(Checkpoint.DISCOVER_TV);
        assertEquals(Checkpoint.DISCOVER_TV, c.phase());
        assertEquals(0, c.page());
        assertEquals(0L, c.lastId());

        // дальше фаза ведёт СВОЁ состояние
        c.setPage(3);
        c.setLastId(42);
        c.setPhase(Checkpoint.CREDITS_MOVIE);
        assertEquals(0, c.page());
        assertEquals(0L, c.lastId());
    }
}
