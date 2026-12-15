package com.kinonit.etl.crawl;

import com.fasterxml.jackson.databind.JsonNode;
import com.kinonit.etl.env.Env;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B2 — краулер TMDB → JSONL-файл (Q14: НЕ в БД; проверку и загрузку
 * делают B2b/B2c). Поведение по спеке §3: 429-бэкофф, ретраи, чекпоинты,
 * resume без повторных запросов, стоп на массовом сбое.
 *
 * <p>Режимы:
 * <ul>
 *   <li><b>bulk</b> (по умолчанию): discover/movie + discover/tv (все
 *       страницы, per_page=50) → credits на каждый тайтл;
 *       фазы discover_movie → discover_tv → credits_movie → credits_tv.</li>
 *   <li><b>dev-subset</b> (--dev-subset): замыкание пула персон (Q18
 *       ступень 2; определение Q23): персоны пула (tools/start_pool_130.csv)
 *       → их filmography (person/{id}/movie_credits + person/{id}/tv_credits)
 *       → credits всех собранных тайтлов. Глубина 1 (филмографии персон,
 *       найденных в credits, не краулятся).</li>
 * </ul>
 *
 * <p>Аргументы:
 * <pre>
 * crawl [--out PATH] [--limit N] [--dev-subset] [--pool FILE] [--force]
 * </pre>
 * {@code --limit N} — максимум тайтлов для фаз credits: movie первой
 * (до N), tv — остаток (смоук Q18 ступень 1: ~1000).
 * {@code --force} — начать заново (удаляет out + sidecar'ы).
 *
 * <p>Exit codes: 0 — завершено; 1 — конфигурация; 2 — аргументы;
 * 4 — массовый сбой/лимит (resume позже тем же аргументом); 130 — стоп.
 */
public final class CrawlTmdb {

    /** TMDB discover отдаёт максимум 20/страницу (кап API, несмотря на
     *  per_page=50) — проверено живым прогоном: запрошено 50, получено 20, */
    private static final int PER_PAGE = 20;
    private static final int LOG_EVERY = 25;

    public static void main(String[] args) {
        int rc = run(args);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    static int run(String[] args) {
        Path out = null;
        Path pool = null;
        int limit = 0;
        boolean devSubset = false;
        boolean force = false;
        for (int i = 0; i < args.length; i++) {
            try {
                switch (args[i]) {
                    case "--out" -> out = Paths.get(require(args, ++i, "--out"));
                    case "--limit" -> limit = parseLimit(require(args, ++i, "--limit"));
                    case "--dev-subset" -> devSubset = true;
                    case "--pool" -> pool = Paths.get(require(args, ++i, "--pool"));
                    case "--force" -> force = true;
                    default -> {
                        System.err.println("Неизвестный аргумент: " + args[i]);
                        usage();
                        return 2;
                    }
                }
            } catch (IllegalArgumentException e) {
                System.err.println(e.getMessage());
                usage();
                return 2;
            }
        }
        String mode = devSubset ? "dev_subset" : "bulk";
        if (out == null) {
            out = Paths.get("data/crawl", devSubset ? "dev_subset.jsonl" : "bulk.jsonl");
        }
        if (limit < 0) {
            System.err.println("--limit должен быть >= 0");
            return 2;
        }

        Env env = Env.load();
        String key = env.get("TMDB_API_KEY");
        if (key == null || key.isBlank()) {
            System.err.println("Нет TMDB_API_KEY в tools/.env (см. tools/.env.example).");
            return 1;
        }

        Checkpoint ckpt;
        try {
            ckpt = initState(out, mode, limit, force);
            if (ckpt == null) {
                return 1;
            }
        } catch (IOException e) {
            System.err.println("Ошибка работы с файлами: " + e);
            return 1;
        }

        if (devSubset && pool == null) {
            pool = Paths.get("tools/start_pool_130.csv");
            if (!Files.exists(pool)) {
                System.err.println("Нет файла пула " + pool + " (укажите --pool).");
                return 1;
            }
            List<Long> ids;
            try {
                ids = PoolFile.readPersonIds(pool);
            } catch (IOException e) {
                System.err.println("Не удалось прочитать пул: " + e);
                return 1;
            }
            System.out.println("[init] dev-subset: пул персон = " + ids.size() + " (" + pool + ")");
        }

        System.out.println("[init] mode=" + mode + " out=" + out
                + " limit=" + (limit == 0 ? "∞" : limit)
                + " phase=" + ckpt.phase()
                + " key=***" + key.substring(Math.max(0, key.length() - 4)) + "…");

        try (TmdbClient client = new TmdbClient(key, new TmdbClient.ProgressListener() {
            public void on429(long total) {
                ckpt.add429();
                System.err.println("  429 (всего " + total + ") — бэкофф…");
            }

            public void onHardFailure(int consecutive) {
                ckpt.addRetry5xx();
                System.err.println("  твёрдый сбой #" + consecutive + " подряд");
            }
        }); JsonlSink sink = JsonlSink.open(out)) {

            // Главный цикл: переходы между фазами — ТОЛЬКО здесь (см. Checkpoint).
            while (!ckpt.isDone()) {
                String ph = ckpt.phase();
                switch (ph) {
                    case Checkpoint.DISCOVER_MOVIE -> {
                        runDiscover(client, sink, out, "movie", ckpt, limit);
                        ckpt.setPhase(Checkpoint.DISCOVER_TV);
                        ckpt.save(out);
                    }
                    case Checkpoint.DISCOVER_TV -> {
                        runDiscover(client, sink, out, "tv", ckpt, limit);
                        ckpt.setPhase(Checkpoint.CREDITS_MOVIE);
                        ckpt.save(out);
                    }
                    case Checkpoint.CREDITS_MOVIE -> {
                        runCredits(client, sink, out, "movie", ckpt);
                        ckpt.setPhase(Checkpoint.CREDITS_TV);
                        ckpt.save(out);
                    }
                    case Checkpoint.CREDITS_TV -> {
                        runCredits(client, sink, out, "tv", ckpt);
                        ckpt.markDone();
                        ckpt.save(out);
                    }
                    case Checkpoint.POOL_PERSONS -> {
                        runPoolPersons(client, sink, out, pool, ckpt);
                        ckpt.setPhase(Checkpoint.POOL_TITLES_MOVIE);
                        ckpt.save(out);
                    }
                    case Checkpoint.POOL_TITLES_MOVIE -> {
                        runCredits(client, sink, out, "movie", ckpt);
                        ckpt.setPhase(Checkpoint.POOL_TITLES_TV);
                        ckpt.save(out);
                    }
                    case Checkpoint.POOL_TITLES_TV -> {
                        runCredits(client, sink, out, "tv", ckpt);
                        ckpt.markDone();
                        ckpt.save(out);
                    }
                    default -> {
                        System.err.println("Неизвестная фаза: " + ph + " (--force для перезапуска)");
                        return 1;
                    }
                }
            }

            System.out.println("[done] " + out + ": строк=" + ckpt.lines()
                    + " req=" + ckpt.requests() + " ok=" + ckpt.ok()
                    + " 404=" + ckpt.missing404()
                    + " 429=" + ckpt.retry429() + " 5xx=" + ckpt.retry5xx());
            System.out.println("[done] дальше: java -jar etl/target/etl.jar validate " + out);
            return 0;
        } catch (TmdbClient.CrawlAbortedException e) {
            System.err.println("[STOP] " + e.getMessage());
            System.err.println("[STOP] resume: тот же аргумент; прогресс в "
                    + Checkpoint.ckptFile(out));
            return 4;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("[STOP] остановлено (Ctrl+C); прогресс сохранён.");
            return 130;
        } catch (Exception e) {
            System.err.println("[ERROR] " + e);
            e.printStackTrace(System.err);
            return 1;
        }
    }

    /**
     * Восстановление/создание состояния. Возвращает null и печатает
     * ошибку, если продолжить нельзя (файл без ckpt, mode/limit не
     * совпадают, файл «короче» ckpt).
     */
    private static Checkpoint initState(Path out, String mode, int limit, boolean force)
            throws IOException {
        if (force) {
            for (Path p : List.of(out, Checkpoint.ckptFile(out), Checkpoint.idsFile(out))) {
                Files.deleteIfExists(p);
            }
            Checkpoint c = Checkpoint.fresh(mode, limit);
            c.save(out);
            System.out.println("[init] --force: начинаю заново: " + out);
            return c;
        }
        Checkpoint ckpt = Checkpoint.load(out);
        if (ckpt == null) {
            if (Files.exists(out) && Files.size(out) > 0) {
                System.err.println("Файл " + out + " без чекпоинта уже существует. "
                        + "Удалите его или используйте --force.");
                return null;
            }
            Checkpoint c = Checkpoint.fresh(mode, limit);
            c.save(out);
            return c;
        }
        if (ckpt.isDone()) {
            System.err.println("Прогон уже завершён (checkpoint: done). Для повторного — --force.");
            return null;
        }
        if (!mode.equals(ckpt.mode())) {
            System.err.println("Файл создан в режиме '" + ckpt.mode()
                    + "', запрошен '" + mode + "'. --force для перезапуска.");
            return null;
        }
        if (limit != ckpt.limit()) {
            System.err.println("--limit не совпадает с чекпоинтом (" + ckpt.limit()
                    + " vs " + limit + "). --force для перезапуска.");
            return null;
        }
        // Строгий resume: в файле ровно ckpt.lines строк.
        JsonlSink.repairTail(out);
        long lines = scanFile(out)[0];
        if (lines > ckpt.lines()) {
            truncateToLine(out, ckpt.lines());
            System.out.println("[resume] обрезан хвост: " + lines + " → " + ckpt.lines()
                    + " строк (строка «впереди» чекпоинта)");
        } else if (lines < ckpt.lines()) {
            System.err.println("Файл " + out + " короче чекпоинта (" + lines + " < "
                    + ckpt.lines() + " строк) — файл меняли вручную? Удалите артефакты или --force.");
            return null;
        }
        System.out.println("[resume] mode=" + mode + " phase=" + ckpt.phase()
                + " page=" + ckpt.page() + " lastId=" + ckpt.lastId()
                + " lines=" + ckpt.lines() + " req=" + ckpt.requests());
        return ckpt;
    }

    // ------------------------------------------------------------ фазы ----

    /**
     * Discover-фаза (bulk). Лимит: movie — до {@code limit} id,
     * tv — до остатка (limit − movie). Бюджет исчерпан → фаза
     * завершается БЕЗ запросов.
     */
    private static void runDiscover(TmdbClient client, JsonlSink sink, Path out,
                                    String mediaType, Checkpoint ckpt, int limit)
            throws Exception {
        String path = "discover/" + mediaType;
        long budget = creditBudget(mediaType, out, limit);
        // seen — дедупликация: пагинация TMDB (sort=popularity) сдвигается,
        // один тайтл может прийти на двух страницах (факт: id 671 в смоуке)
        Set<Long> seen = new HashSet<>(Checkpoint.readIds(out, mediaType));
        if (seen.size() >= budget) {
            System.out.println("[discover_" + mediaType + "] бюджет лимита исчерпан ("
                    + seen.size() + " ≥ " + budget + ") — пропускаю без запросов");
            return;
        }
        int page = ckpt.page() + 1;
        int totalPages = -1;
        while (true) {
            JsonNode r = client.get(path, Map.of(
                    "page", String.valueOf(page),
                    "per_page", String.valueOf(PER_PAGE),
                    "include_adult", "false"));
            if (r == null) {
                throw new TmdbClient.CrawlAbortedException(
                        "discover/" + mediaType + " page " + page + ": HTTP 404 — не ожидалось");
            }
            if (totalPages < 0) {
                totalPages = r.path("total_pages").asInt(0);
            }
            int added = 0;
            for (JsonNode res : r.path("results")) {
                if (res.hasNonNull("id")) {
                    long id = res.get("id").asLong();
                    if (seen.add(id)) {
                        Checkpoint.appendId(out, mediaType, id);
                        added++;
                    }
                }
            }
            sink.append("discover_" + mediaType, path + "?page=" + page, 0, mediaType, r);
            ckpt.bumpLines();
            ckpt.recordRequest(true, false);
            ckpt.setPage(page);
            ckpt.save(out);
            System.out.printf("[discover_%s] стр %d/%d (+%d; всего %d/%d id)%n",
                    mediaType, page, totalPages, added, seen.size(), budget);
            if (page >= totalPages || seen.size() >= budget) {
                break;
            }
            page++;
        }
    }

    /** Бюджет тайтлов для credits-фазы mediaType (Long.MAX — без лимита). */
    private static long creditBudget(String mediaType, Path out, int limit) throws IOException {
        if (limit <= 0) {
            return Long.MAX_VALUE;
        }
        if ("movie".equals(mediaType)) {
            return limit;
        }
        long movies = Checkpoint.readIds(out, "movie").size();
        return Math.max(0, limit - movies);
    }

    /** Credits-фаза: ids из sidecar'а (отсортированы), пропускаем ≤ lastId. */
    private static void runCredits(TmdbClient client, JsonlSink sink, Path out,
                                   String mediaType, Checkpoint ckpt) throws Exception {
        List<Long> ids = Checkpoint.readIds(out, mediaType);
        long last = ckpt.lastId();
        int total = 0;
        for (long id : ids) {
            if (id > last) {
                total++;
            }
        }
        int done = 0;
        long t0 = System.currentTimeMillis();
        for (long id : ids) {
            if (id <= last) {
                continue;
            }
            JsonNode r = client.get(mediaType + "/" + id + "/credits", Map.of());
            if (r == null) {
                ckpt.recordRequest(false, true);
            } else {
                sink.append(mediaType + "_credits", mediaType + "/" + id + "/credits",
                        id, mediaType, r);
                ckpt.bumpLines();
                ckpt.recordRequest(true, false);
            }
            ckpt.setLastId(id);
            ckpt.save(out);
            done++;
            if (done % LOG_EVERY == 0) {
                System.out.printf("[%s] %d/%d (id=%d) %s 429:%d%n",
                        mediaType + "_credits", done, total, id,
                        rate(done, t0), ckpt.retry429());
            }
        }
        System.out.println("[" + mediaType + "_credits] завершено: +" + done + " запросов");
    }

    /** Dev-subset: filmography пула персон (2 запроса на персону). */
    private static void runPoolPersons(TmdbClient client, JsonlSink sink, Path out,
                                       Path pool, Checkpoint ckpt) throws Exception {
        List<Long> persons = PoolFile.readPersonIds(pool);
        // дедупликация собранных тайтлов (одна и та же картина у разных персон)
        Set<Long> movieSeen = new HashSet<>(Checkpoint.readIds(out, "movie"));
        Set<Long> tvSeen = new HashSet<>(Checkpoint.readIds(out, "tv"));
        long last = ckpt.lastId();
        int total = 0;
        for (long pid : persons) {
            if (pid > last) {
                total++;
            }
        }
        int done = 0;
        long t0 = System.currentTimeMillis();
        for (long pid : persons) {
            if (pid <= last) {
                continue;
            }
            collectPersonCreds(client, sink, out, pid, "movie", ckpt, movieSeen);
            collectPersonCreds(client, sink, out, pid, "tv", ckpt, tvSeen);
            ckpt.setLastId(pid);
            ckpt.save(out);
            done++;
            if (done % LOG_EVERY == 0) {
                System.out.printf("[pool_persons] %d/%d (id=%d) %s 429:%d%n",
                        done, total, pid, rate(done * 2, t0), ckpt.retry429());
            }
        }
        System.out.println("[pool_persons] завершено: " + done + " персон");
    }

    private static void collectPersonCreds(TmdbClient client, JsonlSink sink, Path out,
                                           long pid, String kind, Checkpoint ckpt,
                                           Set<Long> seen) throws Exception {
        String path = "person/" + pid + "/" + kind + "_credits";
        JsonNode r = client.get(path, Map.of());
        if (r == null) {
            ckpt.recordRequest(false, true);
            return;
        }
        for (String arrName : new String[]{"cast", "crew"}) {
            for (JsonNode c : r.path(arrName)) {
                if (c.hasNonNull("id")) {
                    long id = c.get("id").asLong();
                    if (seen.add(id)) {
                        Checkpoint.appendId(out, kind, id);
                    }
                }
            }
        }
        sink.append("person_" + kind + "_credits", path, pid, "", r);
        ckpt.bumpLines();
        ckpt.recordRequest(true, false);
    }

    // ----------------------------------------------------------- служебн. --

    private static int parseLimit(String v) {
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--limit требует целое, получено: " + v);
        }
    }

    private static String require(String[] args, int i, String name) {
        if (i >= args.length || args[i].startsWith("--")) {
            throw new IllegalArgumentException(name + " требует значение");
        }
        return args[i];
    }

    private static String rate(long items, long t0) {
        double sec = (System.currentTimeMillis() - t0) / 1000.0;
        if (sec < 1) {
            return "—";
        }
        return String.format(java.util.Locale.ROOT, "%.0f об/мин", items * 60 / sec);
    }

    /** Скан файла: {кол-во строк, смещение после последней строки}. */
    static long[] scanFile(Path f) throws IOException {
        long lines = 0;
        long offset = 0;
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(1 << 20);
            long pos = 0;
            for (int n; (n = ch.read(buf, pos)) > 0; ) {
                buf.flip();
                for (int i = 0; i < buf.limit(); i++) {
                    if (buf.get(i) == '\n') {
                        lines++;
                        offset = pos + i + 1;
                    }
                }
                pos += n;
            }
        }
        return new long[]{lines, offset};
    }

    /** Обрезает файл до N-й строки (N по '\n'). */
    static void truncateToLine(Path f, long n) throws IOException {
        try (FileChannel ch = FileChannel.open(f,
                StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long lines = 0;
            ByteBuffer buf = ByteBuffer.allocate(1 << 20);
            long pos = 0;
            for (int read; (read = ch.read(buf, pos)) > 0; ) {
                buf.flip();
                for (int i = 0; i < buf.limit(); i++) {
                    if (buf.get(i) == '\n') {
                        lines++;
                        if (lines == n) {
                            ch.truncate(pos + i + 1);
                            return;
                        }
                    }
                }
                pos += read;
            }
            ch.truncate(pos); // n строк нет в файле — обрезаем до конца (n == lines)
        }
    }

    static void usage() {
        System.out.println("""
                Использование: java -jar etl/target/etl.jar crawl [аргументы]

                  --out PATH       выходной JSONL (по умолчанию data/crawl/bulk.jsonl
                                   или data/crawl/dev_subset.jsonl для --dev-subset)
                  --limit N        максимум тайтлов для фаз credits (смоук: ~1000)
                  --dev-subset     замыкание пула персон (Q18 ступень 2)
                  --pool FILE      файл пула (по умолчанию tools/start_pool_130.csv)
                  --force          начать заново (удаляет out + .ids + .ckpt.json)
                """);
    }
}
