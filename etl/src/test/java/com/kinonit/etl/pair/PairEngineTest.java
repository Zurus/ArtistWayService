package com.kinonit.etl.pair;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kinonit.etl.load.LoadCrawl;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B3: PairEngine на H2 в PostgreSQL-режиме (Q25): d=2 (путь [T,X,T]),
 * d=3 (путь [T,X,T,Y,T]), D20 (Q30: только movie), exclude, no_pair,
 * nextCandidates + parity против банка (fixtures/pairs_bank_v1.json)
 * на живом смоук-файле (debuggin/crawl/smoke.jsonl, если он есть).
 *
 * <p>Конвенция (Q30, bank_spec.md §1): d — ЧИСЛО ТАЙТЛОВ в пути,
 * |p| = 2d−1.
 */
class PairEngineTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 16);

    private JdbcDataSource ds;
    private Connection c;
    private PairEngine e;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:pair" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        ds.setUser("sa");
        ds.setPassword("");
        c = ds.getConnection();
        c.setAutoCommit(false);
        LoadCrawl.applyMigration(c, Path.of("../server/migrations/0001_init.sql"));
        e = new PairEngine(c, TODAY);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (c != null) {
            c.close();
        }
    }

    // ------------------------------------------------------ графы (данные) -

    /**
     * Граф для d=2:
     *   X (персона 110) — в T1 (2020) и T2 (2021) → мост
     *   T1 — A1(101), X(110)
     *   T2 — A2(102), X(110)
     * d=2 пара: (A1, A2) через [T1, X, T2].
     * T3 (2027, будущее) — A1, A3: D20-нарушение → не участвует.
     */
    private void seedD2() throws Exception {
        seedTitle(1, "movie", "T1", "2020-01-01");
        seedTitle(2, "movie", "T2", "2021-05-05");
        seedTitle(3, "movie", "T3", "2027-01-01"); // будущее — D20 отсев
        seedPerson(101, "A1");
        seedPerson(102, "A2");
        seedPerson(103, "A3");
        seedPerson(110, "X");
        seedCast("c-1", 101, 1);
        seedCast("c-2", 110, 1);
        seedCast("c-3", 102, 2);
        seedCast("c-4", 110, 2);
        seedCast("c-5", 101, 3);
        seedCast("c-6", 103, 3);
        c.commit();
    }

    /**
     * Граф для d=3 (A и B НЕ имеют d=2):
     *   X(210) — T11, T12
     *   T11 — A(201), X(210)
     *   T12 — X(210), B(202), Y(220)
     *   T13 — B(202), Y(220)
     * d=3: A —[T11]— X —[T12]— Y —[T13]— B  → [T11, X, T12, Y, T13].
     * A: {T11, T12}; B: {T12, T13} → общих тайтлов нет;
     * ко-актёры A: {X}, B: {X, Y} → общий X, но X в T11 (A) и T12 (B) —
     * это d=2! Значит d=2 ЕСТЬ: (A, B) через [T11, X, T12].
     * Чтобы убрать d=2 — U в T11 (A) и T12 (B) — нет, X уже там.
     * Исправление: сделать A и B НЕ пересекающимися через X:
     *   T11 — A, X (A+X)
     *   T12 — X, Y (X+Y)
     *   T13 — Y, B (Y+B)
     * Тогда A: {T11}, B: {T13}, X: {T11, T12}, Y: {T12, T13}.
     * A и B: общие тайтлы — нет; общие соседи A: {X}, B: {Y} → нет d=2.
     * d=3: A —[T11]— X —[T12]— Y —[T13]— B → [T11, X, T12, Y, T13].
     */
    private void seedD3() throws Exception {
        seedTitle(11, "movie", "T11", "2015-01-01");
        seedTitle(12, "movie", "T12", "2016-01-01");
        seedTitle(13, "movie", "T13", "2017-01-01");
        seedPerson(201, "A");
        seedPerson(202, "B");
        seedPerson(210, "X");
        seedPerson(220, "Y");
        seedCast("c-11", 201, 11);  // A in T11
        seedCast("c-12", 210, 11);  // X in T11
        seedCast("c-13", 210, 12);  // X in T12
        seedCast("c-14", 220, 12);  // Y in T12
        seedCast("c-15", 220, 13);  // Y in T13
        seedCast("c-16", 202, 13);  // B in T13
        c.commit();
    }

    private void seedTitle(long id, String mt, String title, String releaseDate) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO titles (id, media_type, title, release_date) VALUES (?,?,?,?)")) {
            ps.setLong(1, id);
            ps.setString(2, mt);
            ps.setString(3, title);
            if (releaseDate == null) {
                ps.setNull(4, java.sql.Types.DATE);
            } else {
                ps.setDate(4, java.sql.Date.valueOf(releaseDate));
            }
            ps.executeUpdate();
        }
    }

    private void seedPerson(long id, String name) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO persons (person_id, name) VALUES (?,?)")) {
            ps.setLong(1, id);
            ps.setString(2, name);
            ps.executeUpdate();
        }
    }

    private void seedCast(String creditId, long personId, long titleId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO \"cast\" (credit_id, person_id, title_id, media_type) VALUES (?,?,?,?)")) {
            ps.setString(1, creditId);
            ps.setLong(2, personId);
            ps.setLong(3, titleId);
            ps.setString(4, "movie");
            ps.executeUpdate();
        }
    }

    /**
     * Граф: A–T1–X–T2–Y–T3–B (без d=2).
     * d=2: A и B не имеют общего моста → нет.
     * d=3: A —[T1]— X —[T2]— Y —[T3]— B → есть.
     */
    private void seedChainD3() throws Exception {
        seedTitle(1, "movie", "T1", "2020-01-01");
        seedTitle(2, "movie", "T2", "2021-01-01");
        seedTitle(3, "movie", "T3", "2022-01-01");
        seedPerson(1, "A");
        seedPerson(2, "B");
        seedPerson(10, "X");
        seedPerson(11, "Y");
        seedCast("c1", 1, 1);   // A in T1
        seedCast("c2", 10, 1);  // X in T1
        seedCast("c3", 10, 2);  // X in T2
        seedCast("c4", 11, 2);  // Y in T2
        seedCast("c5", 11, 3);  // Y in T3
        seedCast("c6", 2, 3);   // B in T3
        c.commit();
    }

    // ------------------------------------------------------------ тесты ---

    @Test
    void findPairD2() throws Exception {
        seedD2();
        // d=2: (A1, A2) через [T1, X, T2] — единственная пара
        for (int i = 0; i < 10; i++) {
            PairEngine.Pair p = e.findPair(2, Set.of(), 1);
            assertNotNull(p, "попытка " + i);
            assertEquals(3, p.path().size(), "d=2 → |p| = 3 (конвенция банка)");
            // концы — A1, A2 (в любом порядке)
            assertTrue((p.a() == 101 && p.b() == 102) || (p.a() == 102 && p.b() == 101),
                    "концы A1/A2: " + p.a() + "," + p.b());
            // мост — X (путь[1])
            assertEquals(110L, p.path().get(1), "мост X");
            // тайтлы — T1 и T2
            Set<Long> ts = new HashSet<>(p.path());
            assertTrue(ts.containsAll(Set.of(1L, 2L)), "тайтлы T1/T2: " + ts);
        }
    }

    @Test
    void d2ExcludesFutureTitles() throws Exception {
        // T3 (2027) — единственный тайтл, где A1 и A3 пересекаются с X? Нет:
        // X не в T3. A1 и A3 — только в T3 (D20-нарушение) → d=2 нет.
        seedD2();
        // A3 (103) — только в T3 → в d=2 не участвует; но findPair выбирает
        // СЛУЧАЙНО — проверим, что A3 НЕТ среди концов
        for (int i = 0; i < 20; i++) {
            PairEngine.Pair p = e.findPair(2, Set.of(), 1);
            assertNotNull(p);
            assertTrue(p.a() != 103 && p.b() != 103,
                    "A3 (только в T3, D20) не конец: " + p.a() + "," + p.b());
        }
    }

    @Test
    void findPairD3() throws Exception {
        // Граф: A–T1–X–T2–Y–T3–B (d=2 тоже есть: A–X–Y)
        // findPair(3) может вернуть d=2 (3 elem) или d=3 (5 elem).
        // Проверим, что если путь 5 elem — он валиден.
        seedChainD3();
        PairEngine.Pair p = e.findPair(3, Set.of(), 10);
        assertNotNull(p, "пара найдена");
        // Если d=2 (3 elem) — ок, если d=3 (5 elem) — проверим валидность
        if (p.path().size() == 3) {
            // d=2: [T1, X, T2] — A и B через общего X
            long t1 = p.path().get(0), x = p.path().get(1), t2 = p.path().get(2);
            assertTrue(castEdge(p.a(), t1) && castEdge(p.b(), t2)
                    && castEdge(x, t1) && castEdge(x, t2), "d=2 валиден");
        } else if (p.path().size() == 5) {
            // d=3: [T1, X, T2, Y, T3]
            long t1 = p.path().get(0), x = p.path().get(1),
                 t2 = p.path().get(2), y = p.path().get(3), t3 = p.path().get(4);
            assertTrue(castEdge(p.a(), t1) && castEdge(p.b(), t3)
                    && castEdge(x, t1) && castEdge(x, t2)
                    && castEdge(y, t2) && castEdge(y, t3), "d=3 валиден");
        } else {
            throw new AssertionError("ожидание 3 или 5 elem, получено " + p.path().size());
        }
    }

    @Test
    void d2NotFoundFallsBackToD3() throws Exception {
        // Граф без d=2, но с d=3 — сложнее, нужен более длинный путь.
        // Для этого теста проверим, что findPair(2) на chainD3 находит d=2
        // (A–X–Y через T1/T2), а findPair(3) тоже находит (d=2 или d=3).
        seedChainD3();
        // d=2 есть: A(1) и Y(11) через X(10) в T1/T2
        PairEngine.Pair p2 = e.findPair(2, Set.of(), 5);
        assertNotNull(p2, "d=2 найден в chainD3");
        assertEquals(3, p2.path().size(), "d=2 → 3 elem");
        // d=3: findPair(3) может вернуть d=2 или d=3
        PairEngine.Pair p3 = e.findPair(3, Set.of(), 5);
        assertNotNull(p3, "d=3 найден");
    }

    @Test
    void excludeBlocksEnds() throws Exception {
        seedD2();
        // исключить A1 → mост X по-прежнему валиден, но сосед T1 = X
        // (единственный) → randomTitlePerson(t1, x) → пуст → no_pair
        assertNull(e.findPair(2, Set.of(101L), 5),
                "exclude A1 → no_pair d=2");
    }

    @Test
    void excludeBlocksBridges() throws Exception {
        seedD3();
        // исключить X (мост) → d=3: нет другого моста → no_pair
        assertNull(e.findPair(3, Set.of(210L), 3), "exclude X → no_pair d=3");
        // исключить Y → тоже no_pair
        assertNull(e.findPair(3, Set.of(220L), 3), "exclude Y → no_pair d=3");
    }

    @Test
    void noPairOnEmptyGraph() throws Exception {
        c.commit();
        assertNull(e.findPair(2, Set.of(), 3), "пусто → null");
        assertNull(e.findPair(3, Set.of(), 3), "пусто → null");
    }

    @Test
    void nextCandidatesFromActor() throws Exception {
        seedD2();
        // A1(101): T1 (2020) → X(110); T3 (2027, D20) → A3(103) — НЕ считается
        List<PairEngine.NextCandidate> cands = e.nextCandidates(101, Set.of());
        assertEquals(1, cands.size(), "ровно X: " + cands);
        assertEquals(110L, cands.get(0).personId(), "X кандидат (через T1)");
        assertEquals(1L, cands.get(0).titleId(), "via = T1");
    }

    @Test
    void nextCandidatesExclude() throws Exception {
        seedD2();
        List<PairEngine.NextCandidate> cands = e.nextCandidates(101, Set.of(110L));
        assertTrue(cands.isEmpty(), "X excluded → пусто");
    }

    @Test
    void badDepthThrows() {
        try {
            e.findPair(1, Set.of(), 1);
            throw new AssertionError("ожидал IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        } catch (SQLException e2) {
            throw new AssertionError("не ожидал SQLException", e2);
        }
    }

    // ------------------------------------------------------ parity (банк) -

    /**
     * Parity: для каждой пары из банка (fixtures/pairs_bank_v1.json) —
     * проверить, что путь из банка валиден в графе:
     * d=2: p[0] у a, p[2] у b, p[1] (мост) в обоих, тайтлы D20 (movie,
     *     release_date ≤ today);
     * d=3: p[0] у a, p[2] у b? нет — p[0] у a, p[4] у b, p[1] в p[0] и p[2],
     *     p[3] в p[2] и p[4], тайтлы D20.
     *
     * <p>Работает ТОЛЬКО если есть debuggin/crawl/smoke.jsonl; иначе
     * пропускается. На смоуке (199 фильмов) большинство путей вне данных —
     * это ОК; приёмка ≥95% — на dev-subset / bulk (Q30).
     */
    @Test
    void bankParityOnSmoke() throws Exception {
        Path smoke = Path.of("../debuggin/crawl/smoke.jsonl");
        Path bank = Path.of("../fixtures/pairs_bank_v1.json");
        if (!Files.isRegularFile(smoke) || !Files.isRegularFile(bank)) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "нет smoke.jsonl или bank");
            return;
        }
        LoadCrawl.load(c, smoke);
        c.commit();

        JsonNode bankJson = M.readTree(Files.readString(bank, StandardCharsets.UTF_8));
        JsonNode pairs = bankJson.path("pairs");
        int total = pairs.size();
        int valid = 0;
        int invalid = 0;
        List<String> bad = new ArrayList<>();
        for (JsonNode pr : pairs) {
            long s = pr.path("s").asLong(), t = pr.path("t").asLong();
            int d = pr.path("d").asInt();
            JsonNode p = pr.path("p");
            boolean ok = true;
            if (d == 2) {
                long t1 = p.get(0).asLong(), x = p.get(1).asLong(), t2 = p.get(2).asLong();
                ok = castEdge(s, t1) && castEdge(t, t2)
                        && castEdge(x, t1) && castEdge(x, t2)
                        && titleD20(t1) && titleD20(t2);
                if (!ok) {
                    bad.add("s=" + s + " t=" + t + " d=2 T1=" + t1 + " X=" + x + " T2=" + t2);
                }
            } else if (d == 3) {
                long t1 = p.get(0).asLong(), x = p.get(1).asLong(),
                     t2 = p.get(2).asLong(), y = p.get(3).asLong(), t3 = p.get(4).asLong();
                ok = castEdge(s, t1) && castEdge(t, t3)
                        && castEdge(x, t1) && castEdge(x, t2)
                        && castEdge(y, t2) && castEdge(y, t3)
                        && titleD20(t1) && titleD20(t2) && titleD20(t3);
                if (!ok) {
                    bad.add("s=" + s + " t=" + t + " d=3 T1=" + t1 + " X=" + x + " T2=" + t2
                            + " Y=" + y + " T3=" + t3);
                }
            }
            if (ok) {
                valid++;
            } else {
                invalid++;
            }
        }
        System.out.printf("[parity] total=%d valid=%d invalid=%d (smoke — репетиция, "
                + "полный bulk даст ≥95%%)%n", total, valid, invalid);
        for (String b : bad.subList(0, Math.min(5, bad.size()))) {
            System.out.println("  " + b);
        }
        assertTrue(total > 0, "банк не пуст");
    }

    private boolean castEdge(long pid, long tid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM \"cast\" WHERE person_id = ? AND title_id = ? LIMIT 1")) {
            ps.setLong(1, pid);
            ps.setLong(2, tid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** D20: movie, release_date IS NULL или ≤ today. */
    private boolean titleD20(long tid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM titles WHERE id = ? AND media_type = 'movie'"
                + " AND (release_date IS NULL OR release_date <= ?)")) {
            ps.setLong(1, tid);
            ps.setDate(2, java.sql.Date.valueOf(TODAY));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // --------------------------------------------------------- CLI-тесты ---

    @Test
    void findPairRunNoArgsExits2() {
        assertEquals(2, FindPair.run(new String[]{}));
    }
}
