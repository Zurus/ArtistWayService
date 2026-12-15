package com.kinonit.etl.validate;

import com.kinonit.etl.crawl.Checkpoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValidateCrawlTest {

    @TempDir
    Path tmp;

    /**
     * Windows: антивирус/ОС может запаздывать с освобождением хэндлов,
     * и чистка @TempDir у JUnit падает на «in use» (flaky). Освобождаем
     * сами с ретраями; если каталог уже удалён — чистка JUnit пропускается.
     */
    @AfterEach
    void releaseTmp() throws Exception {
        if (!Files.exists(tmp)) {
            return;
        }
        for (int i = 0; i < 20; i++) {
            try {
                deleteRecursively(tmp);
                return;
            } catch (IOException e) {
                Thread.sleep(50);
            }
        }
        // не освободилось за секунду — оставим JUnit (он упадёт с ошибкой,
        // если хэндл реально застрял — это уже настоящий leak)
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (Files.isDirectory(p)) {
            try (var s = Files.list(p)) {
                for (Path c : s.toList()) {
                    deleteRecursively(c);
                }
            }
        }
        Files.deleteIfExists(p);
    }

    private Path file() {
        return tmp.resolve("c.jsonl");
    }

    /** Мини-файл: 2 discover + 2 movie_credits + 1 tv_credits, всё согласовано. */
    private void writeValidCrawl() throws Exception {
        Path f = file();
        Files.writeString(f, String.join("\n",
                disc("discover/movie?page=1", 1),
                disc("discover/movie?page=2", 2),
                movieCredits(10),
                movieCredits(20),
                tvCredits(30)) + "\n", StandardCharsets.UTF_8);
        Checkpoint.appendId(f, "movie", 10);
        Checkpoint.appendId(f, "movie", 20);
        Checkpoint.appendId(f, "tv", 30);
        Checkpoint c = Checkpoint.fresh("bulk", 0);
        for (int i = 0; i < 5; i++) {
            c.bumpLines();
            c.recordRequest(true, false);
        }
        c.markDone();
        c.save(f);
    }

    private static String disc(String endpoint, int page) {
        return "{\"type\":\"discover_movie\",\"endpoint\":\"" + endpoint
                + "\",\"tmdb_id\":0,\"media_type\":\"movie\""
                + ",\"fetched_at\":\"2026-12-15T09:58:29Z\""
                + ",\"payload\":{\"page\":" + page + ",\"total_pages\":10,"
                + "\"results\":[{\"id\":1}]}}";
    }

    private static String movieCredits(long id) {
        return "{\"type\":\"movie_credits\",\"endpoint\":\"movie/" + id + "/credits\""
                + ",\"tmdb_id\":" + id + ",\"media_type\":\"movie\""
                + ",\"fetched_at\":\"2026-12-15T09:58:30Z\""
                + ",\"payload\":{\"id\":" + id + ",\"cast\":[],\"crew\":[]}}";
    }

    private static String tvCredits(long id) {
        return "{\"type\":\"tv_credits\",\"endpoint\":\"tv/" + id + "/credits\""
                + ",\"tmdb_id\":" + id + ",\"media_type\":\"tv\""
                + ",\"fetched_at\":\"2026-12-15T09:58:31Z\""
                + ",\"payload\":{\"id\":" + id + ",\"cast\":[],\"crew\":[]}}";
    }

    @Test
    void validCrawlPasses() throws Exception {
        writeValidCrawl();
        ValidateCrawl.Result r = ValidateCrawl.validate(file());
        assertTrue(r.errors.isEmpty(), "ошибки: " + r.errors);
        assertTrue(r.warnings.isEmpty(), "предупреждения: " + r.warnings);
        assertEquals(5, r.lines);
        assertEquals(2, r.creditsMovie);
        assertEquals(1, r.creditsTv);
        assertEquals(2L, r.byType.get("discover_movie"));
    }

    @Test
    void badJsonLineIsError() throws Exception {
        Path f = file();
        Files.writeString(f, "{oops\n", StandardCharsets.UTF_8);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertFalse(r.errors.isEmpty());
        assertTrue(r.errors.get(0).contains("строка 1"));
    }

    @Test
    void missingFieldIsError() throws Exception {
        Path f = file();
        Files.writeString(f,
                "{\"type\":\"movie_credits\",\"endpoint\":\"movie/10/credits\""
                        + ",\"media_type\":\"movie\",\"fetched_at\":\"2026-12-15T09:58:30Z\""
                        + ",\"payload\":{\"id\":10,\"cast\":[],\"crew\":[]}}\n", StandardCharsets.UTF_8);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("tmdb_id")), r.errors.toString());
    }

    @Test
    void unknownTypeIsError() throws Exception {
        Path f = file();
        Files.writeString(f,
                "{\"type\":\"wat\",\"endpoint\":\"x\",\"tmdb_id\":1,\"media_type\":\"movie\""
                        + ",\"fetched_at\":\"2026-12-15T09:58:30Z\",\"payload\":{}}\n",
                StandardCharsets.UTF_8);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("type")), r.errors.toString());
    }

    @Test
    void payloadIdMismatchIsError() throws Exception {
        Path f = file();
        Files.writeString(f,
                "{\"type\":\"movie_credits\",\"endpoint\":\"movie/10/credits\""
                        + ",\"tmdb_id\":10,\"media_type\":\"movie\""
                        + ",\"fetched_at\":\"2026-12-15T09:58:30Z\""
                        + ",\"payload\":{\"id\":11,\"cast\":[],\"crew\":[]}}\n", StandardCharsets.UTF_8);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("payload.id")), r.errors.toString());
    }

    @Test
    void dupCreditsIsError() throws Exception {
        Path f = file();
        Files.writeString(f, movieCredits(10) + "\n" + movieCredits(10) + "\n",
                StandardCharsets.UTF_8);
        Checkpoint.appendId(f, "movie", 10);
        Checkpoint c = Checkpoint.fresh("bulk", 0);
        c.bumpLines();
        c.bumpLines();
        c.save(f);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertEquals(1, r.dupCredits);
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("дубль credits")),
                r.errors.toString());
    }

    @Test
    void ckptLinesMismatchIsError() throws Exception {
        writeValidCrawl();
        // переписываем ckpt с неверным lines (прямая правка JSON — поле private)
        Path ck = Checkpoint.ckptFile(file());
        String json = Files.readString(ck, StandardCharsets.UTF_8);
        Files.writeString(ck, json.replace("\"lines\":5", "\"lines\":6"), StandardCharsets.UTF_8);
        ValidateCrawl.Result r = ValidateCrawl.validate(file());
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("ckpt: lines=")),
                r.errors.toString());
    }

    @Test
    void notDoneCkptIsWarningNotError() throws Exception {
        Path f = file();
        Files.writeString(f, disc("discover/movie?page=1", 1) + "\n", StandardCharsets.UTF_8);
        Checkpoint c = Checkpoint.fresh("bulk", 0);
        c.bumpLines();
        c.recordRequest(true, false);
        c.save(f); // phase=discover_movie, НЕ done
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        assertTrue(r.warnings.stream().anyMatch(s -> s.contains("НЕ завершён")),
                r.warnings.toString());
    }

    @Test
    void orphanCreditNotInIdsIsError() throws Exception {
        Path f = file();
        Files.writeString(f, movieCredits(99) + "\n", StandardCharsets.UTF_8);
        Checkpoint.appendId(f, "movie", 10); // 99 там нет
        Checkpoint c = Checkpoint.fresh("bulk", 0);
        c.bumpLines();
        c.recordRequest(true, false);
        c.save(f);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("movie_credits")),
                r.errors.toString());
    }

    @Test
    void idsWithoutCreditsDoneIsWarning() throws Exception {
        writeValidCrawl();
        Checkpoint.appendId(file(), "tv", 77); // id без строки credits
        Checkpoint c = Checkpoint.load(file());
        c.save(file()); // phase=done сохраняется
        ValidateCrawl.Result r = ValidateCrawl.validate(file());
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        assertTrue(r.warnings.stream().anyMatch(s -> s.contains("tv-id без строки")),
                r.warnings.toString());
    }

    @Test
    void emptyFileIsError() throws Exception {
        Path f = file();
        Files.writeString(f, "", StandardCharsets.UTF_8);
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertFalse(r.errors.isEmpty());
    }

    @Test
    void runWithNoArgsExits2() {
        assertEquals(2, ValidateCrawl.run(new String[]{}));
    }

    @Test
    void runWithMissingFileExits2() {
        assertEquals(2, ValidateCrawl.run(new String[]{"нет-такого-файла.jsonl"}));
    }

    @Test
    void badUtf8IsError() throws Exception {
        Path f = file();
        Files.write(f, new byte[]{(byte) 0xFF, (byte) 0xFE, '{', '}'});
        ValidateCrawl.Result r = ValidateCrawl.validate(f);
        assertTrue(r.errors.stream().anyMatch(s -> s.contains("UTF-8")), r.errors.toString());
    }
}
