package com.kinonit.etl.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kinonit.etl.env.Env;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * B2c: лоадер JSONL-краула → БД (Postgres локально/VPS, H2 — тесты, Q25).
 *
 * <p>Один стриминговый проход по файлу, MERGE-upsert'ы (SQL-стандарт,
 * работает и в Postgres 15+, и в H2/PostgreSQL-режиме — оба диалекта
 * проверены, см. debugging.md). Без FK (Q22) порядок pass'ов не важен;
 * идемпотентно: перезапуск по тому же файлу — без дублей.
 *
 * <p>Маппинг (см. Q27):
 * <pre>
 *   discover_movie.results[]  → titles (movie: title, release_date, …)
 *   discover_tv.results[]     → titles (tv: name, first_air_date, …)
 *   movie_credits.cast[]      → persons + cast (title_id = payload.id)
 *   movie_credits.crew[]      → persons + crew
 *   tv_credits                → titles (name из payload.name) + persons + cast/crew
 *   person_{movie,tv}_credits → persons (payload.id/name) + titles (метаданные
 *                               из записей cast[]/crew[]) + cast/crew-рёбра
 *                               (person = payload.id)
 *   все строки                → tmdb_raw (сырой payload)
 * </pre>
 * Movie-credits payload НЕ содержит название фильма (только id/cast/crew) —
 * названия movie-тайтлов берутся из discover-строк и записей person-credits.
 * Тайтл, название которого нигде не встретилось, строки в titles НЕ
 * получает (title NOT NULL), но его рёбра cast/crew загружаются
 * (без FK); имена добирает B2d (movie/{id}).
 */
public final class LoadCrawl {

    private static final ObjectMapper M = new ObjectMapper();
    private static final int BATCH = 5000;      // executeBatch каждые N сгенерированных строк
    private static final int COMMIT_ROWS = 5000; // коммит каждые N строк файла
    private static final int PROGRESS_EVERY = 10000;

    private LoadCrawl() {
    }

    /** Сводка загрузки (для отчёта и тестов). */
    public static final class Result {
        public long lines;
        public long titles;
        public long persons;
        public long cast;
        public long crew;
        public long raw;
        public long skippedEntries;
        public final Map<String, Long> byType = new LinkedHashMap<>();
    }

    /** Запуск из IDE (Q19): те же аргументы, что у CLI-подкоманды load. */
    public static void main(String[] args) {
        System.exit(run(args));
    }

    // ------------------------------------------------------------ CLI ----

    /**
     * load [--url JDBC] [--user U] [--pass P] [--migrate SQLFILE] ФАЙЛ.jsonl
     * Без --url — Postgres по tools/.env (PG*). Exit: 0 — ок, 1 — ошибка, 2 — аргументы.
     */
    public static int run(String[] args) {
        String url = null, user = null, pass = null, migrate = null, file = null;
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--url" -> url = req(args, ++i);
                    case "--user" -> user = req(args, ++i);
                    case "--pass" -> pass = req(args, ++i);
                    case "--migrate" -> migrate = req(args, ++i);
                    default -> {
                        if (file != null) {
                            throw new IllegalArgumentException("лишний аргумент: " + args[i]);
                        }
                        file = args[i];
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("[load] " + e.getMessage());
            usage2();
            return 2;
        }
        if (file == null || !Files.isRegularFile(Path.of(file))) {
            usage2();
            return 2;
        }
        if (url == null) {
            Env env = Env.load();
            String host = env.get("PGHOST", "localhost");
            String port = env.get("PGPORT", "5432");
            String db = env.get("PGDATABASE", "kinonit");
            url = "jdbc:postgresql://" + host + ":" + port + "/" + db;
            user = env.get("PGUSER", "kinonit");
            pass = env.get("PGPASSWORD", "");
        }
        System.out.println("[load] БД: " + url + (user != null ? " (user=" + user + ")" : ""));
        try (Connection c = connect(url, user, pass)) {
            if (migrate != null) {
                applyMigration(c, Path.of(migrate));
                System.out.println("[load] миграция применена: " + migrate);
            }
            Result r = load(c, Path.of(file));
            System.out.printf(Locale.ROOT,
                    "[load] строк файла: %d; в БД: titles %d, persons %d, cast %d, crew %d, tmdb_raw %d; "
                            + "пропущено записей: %d%n",
                    r.lines, r.titles, r.persons, r.cast, r.crew, r.raw, r.skippedEntries);
            r.byType.forEach((t, n) -> System.out.println("        " + t + ": " + n));
            System.out.println("[load] ГОТОВО");
            return 0;
        } catch (SQLException | IOException e) {
            System.err.println("[load] ОШИБКА: " + e);
            return 1;
        }
    }

    private static void usage2() {
        System.err.println("использование: load [--url JDBC] [--user U] [--pass P] [--migrate SQLFILE] ФАЙЛ.jsonl");
    }

    private static String req(String[] a, int i) {
        if (i >= a.length) {
            throw new IllegalArgumentException("у аргумента нет значения: " + a[i - 1]);
        }
        return a[i];
    }

    public static Connection connect(String url, String user, String pass) throws SQLException {
        return DriverManager.getConnection(url, user, pass == null ? "" : pass);
    }

    // ---------------------------------------------------- миграция (DDL) --

    /**
     * Применяет SQL-файл миграции (разделитель — «;» в конце строки;
     * файл идемпотентен). Для H2 автоматически кавычит имя таблицы cast
     * (в H2 это зарезервированное слово, в Postgres кавычки не нужны —
     * там DDL идёт как есть).
     */
    public static void applyMigration(Connection c, Path sqlFile) throws SQLException, IOException {
        String ddl = Files.readString(sqlFile, StandardCharsets.UTF_8);
        boolean h2 = c.getMetaData().getDatabaseProductName()
                .toUpperCase(Locale.ROOT).contains("H2");
        if (h2) {
            // H2-резервированные слова, которые в Postgres свободно
            // используются как идентификаторы (таблица cast, колонка key).
            ddl = ddl
                    .replace("CREATE TABLE IF NOT EXISTS cast (", "CREATE TABLE IF NOT EXISTS \"cast\" (")
                    .replace("ON cast (", "ON \"cast\" (")
                    .replace("    key        TEXT NOT NULL,", "    \"key\"     TEXT NOT NULL,")
                    .replace("    value      TEXT,", "    \"value\" TEXT,")
                    .replace("PRIMARY KEY (key)", "PRIMARY KEY (\"key\")");
        }
        for (String st : ddl.split(";\\s*(?:\\n|$)")) {
            // комментарии в файле «приклеиваются» к следующему утверждению —
            // выкидываем только строки-комментарии, а не всё утверждение
            StringBuilder q = new StringBuilder();
            for (String l : st.split("\n")) {
                String t = l.strip();
                if (t.isEmpty() || t.startsWith("--")) {
                    continue;
                }
                if (q.length() > 0) {
                    q.append(' ');
                }
                q.append(t);
            }
            if (q.isEmpty()) {
                continue;
            }
            try (Statement s = c.createStatement()) {
                s.execute(q.toString());
            }
        }
    }

    // ------------------------------------------------------------- load ---

    public static Result load(Connection c, Path file) throws SQLException, IOException {
        Result r = new Result();
        Pstmts p = new Pstmts(c);
        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                r.lines++;
                processLine(r, line, p);
                if (r.lines % COMMIT_ROWS == 0) {
                    flushBatches(p);
                    c.commit();
                    if (r.lines % PROGRESS_EVERY == 0) {
                        System.out.printf(Locale.ROOT, "[load] %d строк…%n", r.lines);
                    }
                }
            }
        }
        flushBatches(p);
        c.commit();
        return r;
    }

    /** Пять prepared-выражений MERGE (одни на весь файл). */
    private static final class Pstmts {
        final PreparedStatement titles;
        final PreparedStatement persons;
        final PreparedStatement cast;
        final PreparedStatement crew;
        final PreparedStatement raw;

        Pstmts(Connection c) throws SQLException {
            titles = c.prepareStatement(
                    "MERGE INTO titles USING (VALUES (?::int, ?::text, ?::text, ?::text, ?::date, ?::date, ?::text, ?::text, ?::text, ?::double precision, ?::int, ?::double precision, ?::text)) "
                            + "AS src(id, media_type, title, original_title, release_date, first_air_date, original_language, poster_path, backdrop_path, vote_average, vote_count, popularity, overview) "
                            + "ON titles.id = src.id AND titles.media_type = src.media_type "
                            + "WHEN MATCHED THEN UPDATE SET "
                            + "  title = COALESCE(NULLIF(src.title, ''), titles.title), "
                            + "  original_title = COALESCE(src.original_title, titles.original_title), "
                            + "  original_language = COALESCE(src.original_language, titles.original_language), "
                            + "  release_date = COALESCE(src.release_date, titles.release_date), "
                            + "  first_air_date = COALESCE(src.first_air_date, titles.first_air_date), "
                            + "  poster_path = COALESCE(src.poster_path, titles.poster_path), "
                            + "  backdrop_path = COALESCE(src.backdrop_path, titles.backdrop_path), "
                            + "  vote_average = COALESCE(src.vote_average, titles.vote_average), "
                            + "  vote_count = COALESCE(src.vote_count, titles.vote_count), "
                            + "  popularity = COALESCE(src.popularity, titles.popularity), "
                            + "  overview = COALESCE(src.overview, titles.overview) "
                            + "WHEN NOT MATCHED THEN INSERT (id, media_type, title, original_title, release_date, first_air_date, "
                            + "  original_language, poster_path, backdrop_path, vote_average, vote_count, popularity, overview) "
                            + "VALUES (src.id, src.media_type, src.title, src.original_title, src.release_date, src.first_air_date, "
                            + "  src.original_language, src.poster_path, src.backdrop_path, src.vote_average, src.vote_count, src.popularity, src.overview)");
            persons = c.prepareStatement(
                    "MERGE INTO persons USING (VALUES (?::int, ?::text, ?::text, ?::int, ?::text, ?::double precision, ?::text)) "
                            + "AS src(person_id, name, original_name, gender, known_for_department, popularity, profile_path) "
                            + "ON persons.person_id = src.person_id "
                            + "WHEN MATCHED THEN UPDATE SET "
                            + "  name = COALESCE(NULLIF(src.name, ''), persons.name), "
                            + "  original_name = COALESCE(src.original_name, persons.original_name), "
                            + "  gender = COALESCE(src.gender, persons.gender), "
                            + "  known_for_department = COALESCE(src.known_for_department, persons.known_for_department), "
                            + "  popularity = COALESCE(src.popularity, persons.popularity), "
                            + "  profile_path = COALESCE(src.profile_path, persons.profile_path) "
                            + "WHEN NOT MATCHED THEN INSERT (person_id, name, original_name, gender, known_for_department, "
                            + "  popularity, profile_path) "
                            + "VALUES (src.person_id, src.name, src.original_name, src.gender, src.known_for_department, "
                            + "  src.popularity, src.profile_path)");
            cast = c.prepareStatement(
                    "MERGE INTO \"cast\" USING (VALUES (?::text, ?::int, ?::int, ?::text, ?::text, ?::int)) "
                            + "AS src(credit_id, person_id, title_id, media_type, character, ord) "
                            + "ON \"cast\".credit_id = src.credit_id "
                            + "WHEN MATCHED THEN UPDATE SET "
                            + "  person_id = src.person_id, title_id = src.title_id, media_type = src.media_type, "
                            + "  character = src.character, \"order\" = src.ord "
                            + "WHEN NOT MATCHED THEN INSERT (credit_id, person_id, title_id, media_type, character, \"order\") "
                            + "VALUES (src.credit_id, src.person_id, src.title_id, src.media_type, src.character, src.ord)");
            crew = c.prepareStatement(
                    "MERGE INTO crew USING (VALUES (?::text, ?::int, ?::int, ?::text, ?::text, ?::text)) "
                            + "AS src(credit_id, person_id, title_id, media_type, job, department) "
                            + "ON crew.credit_id = src.credit_id "
                            + "WHEN MATCHED THEN UPDATE SET "
                            + "  person_id = src.person_id, title_id = src.title_id, media_type = src.media_type, "
                            + "  job = src.job, department = src.department "
                            + "WHEN NOT MATCHED THEN INSERT (credit_id, person_id, title_id, media_type, job, department) "
                            + "VALUES (src.credit_id, src.person_id, src.title_id, src.media_type, src.job, src.department)");
            raw = c.prepareStatement(
                    "MERGE INTO tmdb_raw USING (VALUES (?::text, ?::int, ?::text, ?::text, ?::timestamp with time zone)) "
                            + "AS src(endpoint, tmdb_id, media_type, payload, fetched_at) "
                            + "ON tmdb_raw.endpoint = src.endpoint AND tmdb_raw.tmdb_id = src.tmdb_id AND tmdb_raw.media_type = src.media_type "
                            + "WHEN MATCHED THEN UPDATE SET payload = src.payload, fetched_at = src.fetched_at "
                            + "WHEN NOT MATCHED THEN INSERT (endpoint, tmdb_id, media_type, payload, fetched_at) "
                            + "VALUES (src.endpoint, src.tmdb_id, src.media_type, src.payload, src.fetched_at)");
        }
    }

    private static void processLine(Result r, String line, Pstmts p) throws SQLException, IOException {
        JsonNode o = M.readTree(line);
        String type = o.path("type").asText("");
        String endpoint = o.path("endpoint").asText("");
        long tmdbId = o.path("tmdb_id").asLong(0);
        String media = o.path("media_type").asText("");
        OffsetDateTime fetched = parseInstant(o.path("fetched_at").asText(""));
        JsonNode payload = o.path("payload");

        r.byType.merge(type, 1L, Long::sum);
        addRaw(p.raw, endpoint, tmdbId, media, line, fetched, r);

        switch (type) {
            case "discover_movie" -> {
                for (JsonNode e : payload.path("results")) {
                    addTitle(p.titles, e.path("id").asInt(-1), "movie",
                            e.path("title"), e.path("original_title"), parseDate(e.path("release_date").asText("")),
                            null, e.path("original_language"), e.path("poster_path"), e.path("backdrop_path"),
                            e.path("vote_average"), e.path("vote_count"), e.path("popularity"), e.path("overview"), r);
                }
            }
            case "discover_tv" -> {
                for (JsonNode e : payload.path("results")) {
                    addTitle(p.titles, e.path("id").asInt(-1), "tv",
                            e.path("name"), e.path("original_name"), null, parseDate(e.path("first_air_date").asText("")),
                            e.path("original_language"), e.path("poster_path"), e.path("backdrop_path"),
                            e.path("vote_average"), e.path("vote_count"), e.path("popularity"), e.path("overview"), r);
                }
            }
            case "movie_credits", "tv_credits" -> {
                String mt = "tv_credits".equals(type) ? "tv" : "movie";
                int titleId = payload.path("id").asInt(-1);
                if (titleId < 0) {
                    r.skippedEntries++;
                    return;
                }
                if ("tv".equals(mt)) {
                    addTitle(p.titles, titleId, "tv", payload.path("name"), null, null, null,
                            null, null, null, null, null, null, null, r);
                }
                loadCreditArrays(p, r, payload, titleId, mt);
            }
            case "person_movie_credits", "person_tv_credits" -> {
                String mt = "person_tv_credits".equals(type) ? "tv" : "movie";
                int personId = payload.path("id").asInt(-1);
                if (personId < 0) {
                    r.skippedEntries++;
                    return;
                }
                addPerson(p.persons, personId, payload.path("name"), null, null, null, null, null, r);
                loadPersonCreditEntries(p, r, payload, personId, mt);
            }
            default -> {
                // неизвестный тип: только tmdb_raw (ValidateCrawl уже ругается)
            }
        }
    }

    /** movie/tv credits: cast[]/crew[] — списки ПЕРСОН. */
    private static void loadCreditArrays(Pstmts p, Result r, JsonNode payload, int titleId, String mt)
            throws SQLException {
        for (JsonNode e : payload.path("cast")) {
            int personId = e.path("id").asInt(-1);
            if (personId < 0) {
                r.skippedEntries++;
                continue;
            }
            addPerson(p.persons, personId, e.path("name"), e.path("original_name"), e.path("gender"),
                    e.path("known_for_department"), e.path("popularity"), e.path("profile_path"), r);
            addCast(p.cast, e.path("credit_id").asText(""), personId, titleId, mt,
                    e.path("character"), e.path("order"), r);
        }
        for (JsonNode e : payload.path("crew")) {
            int personId = e.path("id").asInt(-1);
            if (personId < 0) {
                r.skippedEntries++;
                continue;
            }
            addPerson(p.persons, personId, e.path("name"), e.path("original_name"), e.path("gender"),
                    e.path("known_for_department"), e.path("popularity"), e.path("profile_path"), r);
            addCrew(p.crew, e.path("credit_id").asText(""), personId, titleId, mt,
                    e.path("job"), e.path("department"), r);
        }
    }

    /** person credits: cast[]/crew[] — списки ТАЙТЛОВ (персона = payload.id). */
    private static void loadPersonCreditEntries(Pstmts p, Result r, JsonNode payload, int personId, String mt)
            throws SQLException {
        for (JsonNode e : payload.path("cast")) {
            int titleId = e.path("id").asInt(-1);
            if (titleId < 0) {
                r.skippedEntries++;
                continue;
            }
            addTitle(p.titles, titleId, mt,
                    "tv".equals(mt) ? e.path("name") : e.path("title"),
                    "tv".equals(mt) ? e.path("original_name") : e.path("original_title"),
                    "tv".equals(mt) ? null : parseDate(e.path("release_date").asText("")),
                    "tv".equals(mt) ? parseDate(e.path("first_air_date").asText("")) : null,
                    e.path("original_language"), e.path("poster_path"), e.path("backdrop_path"),
                    e.path("vote_average"), e.path("vote_count"), e.path("popularity"), e.path("overview"), r);
            addCast(p.cast, e.path("credit_id").asText(""), personId, titleId, mt,
                    e.path("character"), e.path("order"), r);
        }
        for (JsonNode e : payload.path("crew")) {
            int titleId = e.path("id").asInt(-1);
            if (titleId < 0) {
                r.skippedEntries++;
                continue;
            }
            addTitle(p.titles, titleId, mt,
                    "tv".equals(mt) ? e.path("name") : e.path("title"),
                    "tv".equals(mt) ? e.path("original_name") : e.path("original_title"),
                    "tv".equals(mt) ? null : parseDate(e.path("release_date").asText("")),
                    "tv".equals(mt) ? parseDate(e.path("first_air_date").asText("")) : null,
                    e.path("original_language"), e.path("poster_path"), e.path("backdrop_path"),
                    e.path("vote_average"), e.path("vote_count"), e.path("popularity"), e.path("overview"), r);
            addCrew(p.crew, e.path("credit_id").asText(""), personId, titleId, mt,
                    e.path("job"), e.path("department"), r);
        }
    }

    // ----------------------------------------------------------- вставка --

    private static void addTitle(PreparedStatement ps, int id, String mt, JsonNode title, JsonNode originalTitle,
                                 LocalDate releaseDate, LocalDate firstAirDate, JsonNode originalLanguage,
                                 JsonNode poster, JsonNode backdrop, JsonNode voteAverage, JsonNode voteCount,
                                 JsonNode popularity, JsonNode overview, Result r) throws SQLException {
        String name = title == null ? null : title.asText(null);
        if (id < 0 || name == null || name.isEmpty()) {
            return; // тайтл без имени — строки не получает (Q27)
        }
        try {
            ps.setInt(1, id);
            ps.setString(2, mt);
            ps.setString(3, name);
            setNullableString(ps, 4, originalTitle);
            setNullableDate(ps, 5, releaseDate);
            setNullableDate(ps, 6, firstAirDate);
            setNullableString(ps, 7, originalLanguage);
            setNullableString(ps, 8, poster);
            setNullableString(ps, 9, backdrop);
            setNullableDouble(ps, 10, voteAverage);
            setNullableInt(ps, 11, voteCount);
            setNullableDouble(ps, 12, popularity);
            setNullableString(ps, 13, overview);
            ps.addBatch();
            r.titles++;
        } catch (SQLException e) {
            throw new SQLException("titles: " + e.getMessage(), e);
        }
    }

    private static void addPerson(PreparedStatement ps, int personId, JsonNode name, JsonNode originalName,
                                  JsonNode gender, JsonNode kfd, JsonNode popularity, JsonNode profile,
                                  Result r) throws SQLException {
        if (personId < 0) {
            return;
        }
        try {
            ps.setInt(1, personId);
            ps.setString(2, name == null ? null : name.asText());
            setNullableString(ps, 3, originalName);
            setNullableInt(ps, 4, gender);
            setNullableString(ps, 5, kfd);
            setNullableDouble(ps, 6, popularity);
            setNullableString(ps, 7, profile);
            ps.addBatch();
            r.persons++;
        } catch (SQLException e) {
            throw new SQLException("persons: " + e.getMessage(), e);
        }
    }

    private static void addCast(PreparedStatement ps, String creditId, int personId, int titleId, String mt,
                                JsonNode character, JsonNode order, Result r) throws SQLException {
        if (creditId == null || creditId.isEmpty()) {
            r.skippedEntries++;
            return;
        }
        try {
            ps.setString(1, creditId);
            ps.setInt(2, personId);
            ps.setInt(3, titleId);
            ps.setString(4, mt);
            setNullableString(ps, 5, character);
            setNullableInt(ps, 6, order);
            ps.addBatch();
            r.cast++;
        } catch (SQLException e) {
            throw new SQLException("cast: " + e.getMessage(), e);
        }
    }

    private static void addCrew(PreparedStatement ps, String creditId, int personId, int titleId, String mt,
                                JsonNode job, JsonNode department, Result r) throws SQLException {
        if (creditId == null || creditId.isEmpty()) {
            r.skippedEntries++;
            return;
        }
        try {
            ps.setString(1, creditId);
            ps.setInt(2, personId);
            ps.setInt(3, titleId);
            ps.setString(4, mt);
            setNullableString(ps, 5, job);
            setNullableString(ps, 6, department);
            ps.addBatch();
            r.crew++;
        } catch (SQLException e) {
            throw new SQLException("crew: " + e.getMessage(), e);
        }
    }

    private static void addRaw(PreparedStatement ps, String endpoint, long tmdbId, String media, String payload,
                               OffsetDateTime fetched, Result r) throws SQLException {
        try {
            ps.setString(1, endpoint);
            ps.setInt(2, (int) tmdbId);
            ps.setString(3, media == null || media.isEmpty() ? "" : media);
            ps.setString(4, payload);
            ps.setObject(5, fetched != null ? fetched : OffsetDateTime.now());
            ps.addBatch();
            r.raw++;
        } catch (SQLException e) {
            throw new SQLException("tmdb_raw: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------ батч/коммит ---

    private static void flushBatches(Pstmts p) throws SQLException {
        p.titles.executeBatch();
        p.persons.executeBatch();
        p.cast.executeBatch();
        p.crew.executeBatch();
        p.raw.executeBatch();
    }

    // ------------------------------------------------------------ утилиты -

    private static LocalDate parseDate(String s) {
        if (s == null || s.isEmpty() || "0001-01-01".equals(s)) {
            return null;
        }
        try {
            return LocalDate.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static OffsetDateTime parseInstant(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void setNullableString(PreparedStatement ps, int i, JsonNode v) throws SQLException {
        if (v == null || v.isNull()) {
            ps.setNull(i, Types.VARCHAR);
        } else {
            ps.setString(i, v.asText());
        }
    }

    private static void setNullableDate(PreparedStatement ps, int i, LocalDate d) throws SQLException {
        if (d == null) {
            ps.setNull(i, Types.DATE);
        } else {
            ps.setObject(i, d);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int i, JsonNode v) throws SQLException {
        if (v == null || v.isNull() || !v.isNumber()) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setInt(i, v.asInt());
        }
    }

    private static void setNullableDouble(PreparedStatement ps, int i, JsonNode v) throws SQLException {
        if (v == null || v.isNull() || !v.isNumber()) {
            ps.setNull(i, Types.DOUBLE);
        } else {
            ps.setDouble(i, v.asDouble());
        }
    }
}
