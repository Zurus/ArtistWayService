package com.kinonit.etl.load;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B2c на H2 в PostgreSQL-режиме (Q25): миграция 0001_init.sql +
 * загрузка мини-файла краула + идемпотентный перезапуск.
 */
class LoadCrawlTest {

    @TempDir
    Path tmp;

    private JdbcDataSource ds;
    private Connection c;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        // уникальное имя на тест — изоляция (БД умирает вместе с последним коннектом)
        ds.setURL("jdbc:h2:mem:load" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        ds.setUser("sa");
        ds.setPassword("");
        c = ds.getConnection();
        c.setAutoCommit(false);
        // миграция — ровно та, что применится к Postgres (Q28: кавычки
        // "cast"/"key"/"value" в самом SQL, работают в обоих диалектах)
        LoadCrawl.applyMigration(c, Path.of("../server/migrations/0001_init.sql"));
        c.commit();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (c != null) {
            c.close();
        }
    }

    private long count(String table, String cond) throws SQLException {
        String sql = "SELECT count(*) FROM " + table + (cond == null ? "" : " WHERE " + cond);
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 2 discover-результата (movie) + credits на 2 персоны в cast и 1 в crew. */
    private Path writeCrawl() throws IOException {
        Path f = tmp.resolve("t.jsonl");
        String discover = "{\"type\":\"discover_movie\",\"endpoint\":\"discover/movie?page=1\""
                + ",\"tmdb_id\":0,\"media_type\":\"movie\",\"fetched_at\":\"2026-12-15T09:58:29Z\""
                + ",\"payload\":{\"page\":1,\"total_pages\":10,\"results\":["
                + "{\"id\":11,\"title\":\"A Film\",\"original_title\":\"A Film\",\"release_date\":\"2020-05-01\","
                + "\"original_language\":\"en\",\"poster_path\":\"/p1.jpg\",\"backdrop_path\":\"/b1.jpg\","
                + "\"vote_average\":7.5,\"vote_count\":100,\"popularity\":2.5,\"overview\":\"ov\"},"
                + "{\"id\":22,\"title\":\"B Series\",\"original_title\":\"B Series\",\"release_date\":\"0001-01-01\","
                + "\"original_language\":\"ru\"}]}}";
        String credits = "{\"type\":\"movie_credits\",\"endpoint\":\"movie/11/credits\""
                + ",\"tmdb_id\":11,\"media_type\":\"movie\",\"fetched_at\":\"2026-12-15T09:58:30Z\""
                + ",\"payload\":{\"id\":11,\"cast\":["
                + "{\"id\":100,\"name\":\"Actor One\",\"original_name\":\"Actor One\",\"gender\":2,"
                + "\"known_for_department\":\"Acting\",\"popularity\":3.0,\"profile_path\":\"/a1.jpg\","
                + "\"character\":\"Self\",\"credit_id\":\"c-1\",\"order\":0},"
                + "{\"id\":200,\"name\":\"Actor Two\",\"gender\":1,\"popularity\":1.5,"
                + "\"character\":\"Co-star\",\"credit_id\":\"c-2\",\"order\":1}],"
                + "\"crew\":[{\"id\":300,\"name\":\"Dir One\",\"gender\":2,"
                + "\"department\":\"Directing\",\"job\":\"Director\","
                + "\"credit_id\":\"w-1\"}]}}";
        Files.writeString(f, discover + "\n" + credits + "\n", StandardCharsets.UTF_8);
        return f;
    }

    @Test
    void migrationCreatesTablesOnH2() throws Exception {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM information_schema.tables "
                     + "WHERE lower(table_schema)='public'")) {
            rs.next();
            // 14 таблиц из 0001_init.sql
            assertEquals(14, rs.getLong(1));
        }
        assertTrue(count("persons", null) == 0);
        assertTrue(count("tmdb_raw", null) == 0);
    }

    @Test
    void loadsDiscoverAndCredits() throws Exception {
        Path f = writeCrawl();
        LoadCrawl.Result r = LoadCrawl.load(c, f);
        c.commit();

        assertEquals(2, r.lines);
        assertEquals(2, r.titles);
        assertEquals(3, r.persons);
        assertEquals(2, r.cast);
        assertEquals(1, r.crew);
        assertEquals(2, r.raw);

        assertEquals(2, count("titles", "media_type='movie'"));
        assertEquals(3, count("persons", null));
        assertEquals(2, count("\"cast\"", null));
        assertEquals(1, count("crew", null));
        assertEquals(2, count("tmdb_raw", null));

        // даты: валидная + заглушка 0001-01-01 → NULL
        assertEquals(1, count("titles", "release_date IS NOT NULL AND id=11"));
        assertEquals(1, count("titles", "release_date IS NULL AND id=22"));
        // персона: все поля из credits
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT name, gender, known_for_department FROM persons WHERE person_id=100")) {
            rs.next();
            assertEquals("Actor One", rs.getString(1));
            assertEquals(2, rs.getInt(2));
            assertEquals("Acting", rs.getString(3));
        }
        // ребро cast: персона/тайтл/роль/order
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT person_id, title_id, character, \"order\" FROM \"cast\" WHERE credit_id='c-2'")) {
            rs.next();
            assertEquals(200, rs.getInt(1));
            assertEquals(11, rs.getInt(2));
            assertEquals("Co-star", rs.getString(3));
            assertEquals(1, rs.getInt(4));
        }
        // tmdb_raw: payload сохранён как JSON
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT payload FROM tmdb_raw WHERE endpoint='movie/11/credits'")) {
            rs.next();
            String payload = rs.getString(1);
            // H2 (PG mode) хранит jsonb непрозрачно и getString отдаёт
            // JSON-закодированную строку (двойное кодирование);
            // Postgres отдаёт сам документ. Декодируем при необходимости.
            if (payload.startsWith("\"")) {
                payload = new com.fasterxml.jackson.databind.ObjectMapper().readValue(payload, String.class);
            }
            assertTrue(payload.contains("\"cast\""), "actual payload: " + payload);
        }
    }

    @Test
    void secondLoadIsIdempotent() throws Exception {
        Path f = writeCrawl();
        LoadCrawl.load(c, f);
        c.commit();
        LoadCrawl.load(c, f);
        c.commit();

        assertEquals(2, count("titles", null));
        assertEquals(3, count("persons", null));
        assertEquals(2, count("\"cast\"", null));
        assertEquals(1, count("crew", null));
        assertEquals(2, count("tmdb_raw", null));
    }

    @Test
    void personCredsLoadTitlesAndEdges() throws Exception {
        Path f = tmp.resolve("p.jsonl");
        // person credits: cast[] — ТАЙТЛЫ (не персоны), персона = payload.id
        String line = "{\"type\":\"person_movie_credits\",\"endpoint\":\"person/2283/movie_credits\""
                + ",\"tmdb_id\":2283,\"media_type\":\"person\",\"fetched_at\":\"2026-12-15T10:00:00Z\""
                + ",\"payload\":{\"id\":2283,\"name\":\"Stanley Tucci\",\"cast\":["
                + "{\"credit_id\":\"pc-1\",\"character\":\"Lead\",\"order\":0,\"id\":555,"
                + "\"title\":\"Some Movie\",\"original_title\":\"Some Movie\",\"release_date\":\"2019-01-01\"}],"
                + "\"crew\":["
                + "{\"credit_id\":\"pw-1\",\"department\":\"Writing\",\"job\":\"Writer\",\"id\":666,"
                + "\"title\":\"Other Movie\"}]}}";
        Files.writeString(f, line + "\n", StandardCharsets.UTF_8);

        LoadCrawl.Result r = LoadCrawl.load(c, f);
        c.commit();

        assertEquals(1, r.persons);
        assertEquals(2, r.titles);
        assertEquals(1, r.cast);
        assertEquals(1, r.crew);

        assertEquals(1, count("persons", "person_id=2283"));
        assertEquals(1, count("titles", "id=555"));
        assertEquals(1, count("titles", "id=666"));
        // ребро: персона 2283 → тайтл 555
        assertEquals(1, count("\"cast\"", "person_id=2283 AND title_id=555"));
        assertEquals(1, count("crew", "person_id=2283 AND title_id=666"));
    }

    @Test
    void titleWithoutNameGetsNoTitleRowButEdgesLoaded() throws Exception {
        Path f = tmp.resolve("c.jsonl");
        // movie_credits без discover: название тайтла неизвестно
        String line = "{\"type\":\"movie_credits\",\"endpoint\":\"movie/999/credits\""
                + ",\"tmdb_id\":999,\"media_type\":\"movie\",\"fetched_at\":\"2026-12-15T10:00:00Z\""
                + ",\"payload\":{\"id\":999,\"cast\":[{\"id\":42,\"name\":\"Nobody\","
                + "\"character\":\"X\",\"credit_id\":\"nc-1\",\"order\":0}],\"crew\":[]}}";
        Files.writeString(f, line + "\n", StandardCharsets.UTF_8);

        LoadCrawl.Result r = LoadCrawl.load(c, f);
        c.commit();

        assertEquals(0, count("titles", null)); // title NOT NULL — строки нет
        assertEquals(1, count("\"cast\"", "title_id=999")); // ребро загружено (без FK)
        assertEquals(1, count("persons", "person_id=42"));
        assertTrue(r.skippedEntries == 0);
    }

    @Test
    void runNoArgsExits2() {
        assertEquals(2, LoadCrawl.run(new String[]{}));
    }

    @Test
    void runMissingFileExits2() {
        assertEquals(2, LoadCrawl.run(new String[]{"нет-такого.jsonl"}));
    }
}
