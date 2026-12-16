package com.kinonit.etl.pair;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * B3: движок пар — SQL-запросы над графом актёр—тайтл
 * (docs/backend_spec.md §3.2; приёмка — debugging.md B3).
 *
 * <p>Граф: persons × titles через "cast" (crew не участвует). Глубина d —
 * число тайтлов в пути (конвенция банка, fixtures/pairs_bank_v1.json):
 * d=2 → путь [T, X, T] (общий ко-актёр X), d=3 → путь [T, X, T, Y, T]
 * (мосты X, Y). Конвенция банка (fixtures/pairs_bank_v1.json, bank_spec.md
 * §1): d — ЧИСЛО ТАЙТЛОВ В ПУТИ, |p| = 2d−1. D20: тайтлы с
 * release_date > today не участвуют (Q30).
 *
 * <p>Случайный выбор концов: ORDER BY id LIMIT 1 OFFSET mod(random(), N)
 * (Q30). Каждый findPair — 2-3 быстрых запроса (count + выборка), без
 * ORDER BY random() на 30–50 млн рёбер.
 *
 * <p>Методы:
 * <ul>
 *   <li>{@link #findPair} — основная пара (контракт /pair, без фильтров);</li>
 *   <li>{@link #nextCandidates} — свободный ход (контракт /person/{id}/next).</li>
 * </ul>
 *
 * <p>Диалект: один SQL для Postgres 15+ и H2/PostgreSQL-режиме (Q25).
 */
public final class PairEngine {

    private final Connection c;
    /** D20: тайтлы с release_date позже этой даты не участвуют в пути. */
    private final LocalDate today;

    public PairEngine(Connection c, LocalDate today) {
        this.c = c;
        this.today = today;
    }

    // ------------------------------------------------------------- модели -

    public record Pair(long a, long b, List<Long> path) {}

    public record NextCandidate(long personId, long titleId) {}

    // --------------------------------------------------------- findPair ---

    /**
     * Находит пару (a, b) глубины до maxDepth (d — число тайтлов в пути,
     * конвенция банка). exclude — персоны, которые не могут быть концами
     * (и не могут быть мостом). null — пары нет (контракт: 404 no_pair + hint).
     *
     * @param maxDepth 2 или 3 (контракт: enum [2,3])
     * @param attempts сколько попыток случайного выбора (каждая — 2-3 запроса)
     */
    public Pair findPair(int maxDepth, Set<Long> exclude, int attempts) throws SQLException {
        if (maxDepth < 2 || maxDepth > 3) {
            throw new IllegalArgumentException("d: 2 или 3, получено " + maxDepth);
        }
        Set<Long> ex = exclude == null ? Set.of() : exclude;
        for (int i = 0; i < Math.max(1, attempts); i++) {
            Pair p = findPairD2(ex);
            if (p != null) {
                return p;
            }
            if (maxDepth == 3) {
                Pair p3 = findPairD3(ex);
                if (p3 != null) {
                    return p3;
                }
            }
        }
        return null;
    }

    /** d=2: (a, b) — два актёра, связанные общим ко-актёром X через T1, T2.
     *  Путь — [T1, X, T2] (конвенция банка: |p| = 2d−1 = 3). */
    private Pair findPairD2(Set<Long> exclude) throws SQLException {
        // 1) случайный «мост» X: персона с >= 2 D20-тайтлами (не в exclude)
        long cnt = countD30Bridges(exclude);
        if (cnt <= 0) {
            return null;
        }
        long k = rndLong(cnt);
        Long x = fetchOne(
            "SELECT p.person_id FROM persons p"
            + " JOIN (SELECT person_id FROM \"cast\" c JOIN titles t ON t.id = c.title_id"
            + "       AND (t.release_date IS NULL OR t.release_date <= ?)"
            + "       GROUP BY person_id HAVING count(DISTINCT title_id) >= 2) m"
            + "   ON m.person_id = p.person_id"
            + notInExcluded("p.person_id", exclude, 2)
            + " ORDER BY p.person_id LIMIT 1 OFFSET ?",
            ps -> {
                ps.setDate(1, java.sql.Date.valueOf(today));
                int i = setExcluded(ps, exclude, 2);
                ps.setLong(i, k);
            });
        if (x == null) {
            return null;
        }
        // 2) D20-тайтлы моста X
        List<Long> xTitles = personTitles(x);
        if (xTitles.size() < 2) {
            return null;
        }
        // 3) два случайных тайтла X; у каждого — случайный «сосед» (не X,
        //    не exclude); если соседи совпали — пробуем другой тайтл (≤ 5 попыток)
        int n = xTitles.size();
        for (int attempt = 0; attempt < 5; attempt++) {
            int i1 = rnd(n), i2;
            do { i2 = rnd(n); } while (i2 == i1);
            long t1 = xTitles.get(i1), t2 = xTitles.get(i2);
            Long a = randomTitlePerson(t1, x, exclude);
            Long b = randomTitlePerson(t2, x, exclude);
            if (a == null || b == null || a.equals(b)) {
                continue;
            }
            return new Pair(a, b, List.of(t1, x, t2));
        }
        return null;
    }

    /** d=3: (a, b) — через два моста X, Y (T1–X–T2–Y–T3).
     *  Путь — [T1, X, T2, Y, T3] (конвенция банка: |p| = 5).
     *  Алгоритм (как find_d3_path в generate_pair_bank.py):
     *  1) X — ко-актёр A с >= 2 D20-тайтлами;
     *  2) T1 — тайтл A с X;
     *  3) T2 — тайтл X (≠ T1);
     *  4) Y — общий актёр T2 и B (не X, не A, не B);
     *  5) T3 — тайтл B с Y; B — сосед T3 (не Y).
     *  Если A и B уже связаны d=2 — путь d=2 (находится раньше).
     */
    private Pair findPairD3(Set<Long> exclude) throws SQLException {
        // 1) случайный «мост» X (>= 2 D20-тайтла)
        long cnt = countD30Bridges(exclude);
        if (cnt <= 0) {
            return null;
        }
        long k = rndLong(cnt);
        Long x = fetchOne(
            "SELECT p.person_id FROM persons p"
            + " JOIN (SELECT person_id FROM \"cast\" c JOIN titles t ON t.id = c.title_id"
            + "       AND (t.release_date IS NULL OR t.release_date <= ?)"
            + "       GROUP BY person_id HAVING count(DISTINCT title_id) >= 2) m"
            + "   ON m.person_id = p.person_id"
            + notInExcluded("p.person_id", exclude, 2)
            + " ORDER BY p.person_id LIMIT 1 OFFSET ?",
            ps -> {
                ps.setDate(1, java.sql.Date.valueOf(today));
                int i = setExcluded(ps, exclude, 2);
                ps.setLong(i, k);
            });
        if (x == null) {
            return null;
        }
        List<Long> xTitles = personTitles(x);
        if (xTitles.size() < 2) {
            return null;
        }
        // 2) T1 — случайный тайтл X; A — случайный сосед T1 (не X)
        int n = xTitles.size();
        long t1 = xTitles.get(rnd(n));
        Long a = randomTitlePerson(t1, x, exclude);
        if (a == null) {
            return null;
        }
        // 3) T2 — случайный тайтл X (≠ T1)
        List<Long> xTitlesMinusT1 = new ArrayList<>(xTitles);
        xTitlesMinusT1.remove(Long.valueOf(t1));
        if (xTitlesMinusT1.isEmpty()) {
            return null;
        }
        long t2 = xTitlesMinusT1.get(rnd(xTitlesMinusT1.size()));
        // 4) B — сосед T2 (не X, не A)
        Long b = randomTitlePersonExcluding(t2, Set.of(x, a), exclude);
        if (b == null) {
            return null;
        }
        // 5) Y — общий актёр T2 и B (не X, не A, не B)
        Set<Long> t2Persons = titlePersonSet(t2);
        Set<Long> bPersons = titlePersonSet(b);
        List<Long> ys = new ArrayList<>();
        for (long y : t2Persons) {
            if (y != x && y != a && y != b && bPersons.contains(y)
                    && !exclude.contains(y)) {
                ys.add(y);
            }
        }
        if (ys.isEmpty()) {
            return null;
        }
        long y = ys.get(rnd(ys.size()));
        // 6) T3 — тайтл B с Y (≠ T2)
        List<Long> bTitles = personTitles(b);
        List<Long> bTitlesWithY = new ArrayList<>();
        for (long t : bTitles) {
            if (t != t2 && titlePersonSet(t).contains(y)) {
                bTitlesWithY.add(t);
            }
        }
        if (bTitlesWithY.isEmpty()) {
            return null;
        }
        long t3 = bTitlesWithY.get(rnd(bTitlesWithY.size()));
        return new Pair(a, b, List.of(t1, x, t2, y, t3));
    }

    private long countD30Bridges(Set<Long> exclude) throws SQLException {
        return countOne(
            "SELECT count(*) FROM persons p"
            + " JOIN (SELECT person_id FROM \"cast\" c JOIN titles t ON t.id = c.title_id"
            + "       AND (t.release_date IS NULL OR t.release_date <= ?)"
            + "       GROUP BY person_id HAVING count(DISTINCT title_id) >= 2) m"
            + "   ON m.person_id = p.person_id"
            + notInExcluded("p.person_id", exclude, 2),
            ps -> {
                ps.setDate(1, java.sql.Date.valueOf(today));
                setExcluded(ps, exclude, 2);
            });
    }

    /** D20-тайтлы персоны. */
    private List<Long> personTitles(long personId) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT DISTINCT c.title_id FROM \"cast\" c JOIN titles t ON t.id = c.title_id"
                + " WHERE c.person_id = ? AND (t.release_date IS NULL OR t.release_date <= ?)"
                + " ORDER BY c.title_id")) {
            ps.setLong(1, personId);
            ps.setDate(2, java.sql.Date.valueOf(today));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
        }
        return out;
    }

    /** Персоны тайтла (без exclude) — Set. */
    private Set<Long> titlePersonSet(long titleId) throws SQLException {
        Set<Long> out = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT DISTINCT person_id FROM \"cast\" WHERE title_id = ?")) {
            ps.setLong(1, titleId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
        }
        return out;
    }

    /** Случайный «сосед» тайтла (не в blocked, не в exclude). */
    private Long randomTitlePerson(long titleId, long blockedPerson, Set<Long> exclude) throws SQLException {
        return randomTitlePersonExcluding(titleId, Set.of(blockedPerson), exclude);
    }

    private Long randomTitlePersonExcluding(long titleId, Set<Long> blocked, Set<Long> exclude) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT DISTINCT person_id FROM \"cast\" WHERE title_id = ?"
                + notInExcluded("person_id", blocked, 2)
                + notInExcluded("person_id", exclude, 2 + blocked.size()))) {
            ps.setLong(1, titleId);
            int i = 2;
            for (long b : blocked) {
                ps.setLong(i++, b);
            }
            for (long e : exclude) {
                ps.setLong(i++, e);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
        }
        if (out.isEmpty()) {
            return null;
        }
        return out.get(rnd(out.size()));
    }

    // ------------------------------------------------ nextCandidates -----

    /**
     * Свободный ход: кандидаты следующего шага от персоны p через D20-тайтлы.
     * Контракт /person/{id}/next: {candidates: [{person, via}]}.
     * via — тайтл, через которого кандидат связан.
     */
    public List<NextCandidate> nextCandidates(long p, Set<Long> exclude) throws SQLException {
        String sql =
            "SELECT DISTINCT c2.person_id AS next_id, c1.title_id AS via"
            + " FROM \"cast\" c1"
            + " JOIN titles t ON t.id = c1.title_id AND (t.release_date IS NULL OR t.release_date <= ?)"
            + " JOIN \"cast\" c2 ON c2.title_id = c1.title_id AND c2.person_id <> ?"
            + " WHERE c1.person_id = ?"
            + notInExcluded("c2.person_id", exclude, 4)
            + " ORDER BY c2.person_id, c1.title_id";
        List<NextCandidate> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setDate(1, java.sql.Date.valueOf(today));
            ps.setLong(2, p);
            ps.setLong(3, p);
            setExcluded(ps, exclude, 4);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new NextCandidate(rs.getLong(1), rs.getLong(2)));
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------- утилиты -

    /**
     * « AND col NOT IN (…)» либо пустая строка (если exclude пуст).
     * ВАЖНО: пустой NOT IN (NULL) отфильтровывает ВСЁ — поэтому для пустого
     * набора фраза не добавляется вовсе.
     * @param col колонка (с префиксом таблицы, если нужно)
     * @param exclude набор исключаемых персон
     * @param nextParamIndex индекс первого «?» под exclude (1-based);
     *        возврат — тот же index, сдвинутый на размер набора
     */
    private static String notInExcluded(String col, Set<Long> exclude, int nextParamIndex) {
        if (exclude == null || exclude.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" AND ").append(col).append(" NOT IN (");
        for (int i = 0; i < exclude.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.append(')').toString();
    }

    /** Ставит параметры exclude, начиная с index; возвращает следующий индекс. */
    private static int setExcluded(PreparedStatement ps, Set<Long> exclude, int index) throws SQLException {
        int i = index;
        if (exclude != null) {
            for (long e : exclude) {
                ps.setLong(i++, e);
            }
        }
        return i;
    }

    private Long fetchOne(String sql, ParamSetter ps) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            ps.set(p);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return rs.getLong(1);
            }
        }
    }

    private long countOne(String sql, ParamSetter ps) throws SQLException {
        Long v = fetchOne(sql, ps);
        return v == null ? 0 : v;
    }

    @FunctionalInterface
    private interface ParamSetter {
        void set(PreparedStatement ps) throws SQLException;
    }

    private static int rnd(int n) {
        return (int) Math.floorMod(java.util.concurrent.ThreadLocalRandom.current().nextLong(), n);
    }

    private static long rndLong(long n) {
        return Math.floorMod(java.util.concurrent.ThreadLocalRandom.current().nextLong(), n);
    }
}
