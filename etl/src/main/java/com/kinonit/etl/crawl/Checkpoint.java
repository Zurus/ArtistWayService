package com.kinonit.etl.crawl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Sidecar-чекпоинт краула (Q14/задача B2): состояние для resume.
 * Файл {@code <out>.ckpt.json}; запись атомарная (tmp → move).
 *
 * <p>Порядок фаз:
 * <ul>
 *   <li>bulk: {@code discover_movie → discover_tv → credits_movie →
 *       credits_tv → done};</li>
 *   <li>dev-subset: {@code pool_persons → pool_titles_movie →
 *       pool_titles_tv → done}.</li>
 * </ul>
 * discover — по страницам ({@code page} = последняя ОБРАБОТАННАЯ),
 * credits/pool — по id (список в sidecar {@code *.ids},
 * {@code lastId} = последний обработанный). Переходы между фазами
 * делает ТОЛЬКО главный цикл (CrawlTmdb) — после каждого завершённого
 * шага; внутри-фазные методы чистые. Это гарантирует, что после
 * любого kill resume не потеряет шаг и не зациклится.
 * Правило долговечности: чекпоинт сохраняется ПОСЛЕ flush строки в
 * JSONL и ПОСЛЕ append id в *.ids (порядок: строка → ids → ckpt).
 * При resume «лишняя» строка в JSONL допустима (load — upsert).
 */
public final class Checkpoint {

    public static final String DONE = "done";

    public static final String DISCOVER_MOVIE = "discover_movie";
    public static final String DISCOVER_TV = "discover_tv";
    public static final String CREDITS_MOVIE = "credits_movie";
    public static final String CREDITS_TV = "credits_tv";
    public static final String POOL_PERSONS = "pool_persons";
    /** dev-subset: credits собранных тайтлов — сначала movie, потом tv. */
    public static final String POOL_TITLES_MOVIE = "pool_titles_movie";
    public static final String POOL_TITLES_TV = "pool_titles_tv";

    private static final ObjectMapper M = new ObjectMapper();

    private String mode;          // "bulk" | "dev_subset"
    private String phase;
    private int page;             // discover: последняя обработанная страница
    private long lastId;          // credits/pool: последний обработанный id
    private int limit;            // 0 = без лимита
    private long lines;           // строк в JSONL по чекпоинту (resume без дублей)
    private long requests;
    private long ok;
    private long missing404;
    private long retry429;
    private long retry5xx;

    public Checkpoint() {
    }

    public static Checkpoint fresh(String mode, int limit) {
        Checkpoint c = new Checkpoint();
        c.mode = mode;
        c.limit = limit;
        c.phase = "bulk".equals(mode) ? DISCOVER_MOVIE : POOL_PERSONS;
        return c;
    }

    public static Path ckptFile(Path outJsonl) {
        return outJsonl.resolveSibling(outJsonl.getFileName() + ".ckpt.json");
    }

    public static Path idsFile(Path outJsonl) {
        return outJsonl.resolveSibling(outJsonl.getFileName() + ".ids");
    }

    public static Checkpoint load(Path outJsonl) throws IOException {
        Path p = ckptFile(outJsonl);
        if (!Files.exists(p)) {
            return null;
        }
        JsonNode n = M.readTree(Files.readString(p, StandardCharsets.UTF_8));
        Checkpoint c = new Checkpoint();
        c.mode = n.path("mode").asText();
        c.phase = n.path("phase").asText();
        c.page = n.path("page").asInt();
        c.lastId = n.path("last_id").asLong();
        c.limit = n.path("limit").asInt();
        c.lines = n.path("lines").asLong();
        c.requests = n.path("requests").asLong();
        c.ok = n.path("ok").asLong();
        c.missing404 = n.path("missing404").asLong();
        c.retry429 = n.path("retry429").asLong();
        c.retry5xx = n.path("retry5xx").asLong();
        return c;
    }

    /** Атомарное сохранение (tmp → atomic move). */
    public void save(Path outJsonl) throws IOException {
        ObjectNode n = M.createObjectNode();
        n.put("version", 1);
        n.put("mode", mode);
        n.put("phase", phase);
        n.put("page", page);
        n.put("last_id", lastId);
        n.put("limit", limit);
        n.put("lines", lines);
        n.put("requests", requests);
        n.put("ok", ok);
        n.put("missing404", missing404);
        n.put("retry429", retry429);
        n.put("retry5xx", retry5xx);
        n.put("updated_at", Instant.now().toString());
        Path p = ckptFile(outJsonl);
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        if (p.getParent() != null) {
            Files.createDirectories(p.getParent()); // первый запуск: data/crawl ещё нет
        }
        Files.writeString(tmp, M.writeValueAsString(n), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Смена фазы. page/lastId — ОДНО состояние на чекпоинт, а фазы
     * живут в разных масштабах (discover page 1..N; credits/pool — id
     * movie/tv/person), поэтому при переходе оба обнуляются.
     * Безопасно для resume: setPhase вызывается в главном цикле ТОЛЬКО
     * до сохранения чекпоинта нового состояния, а kill между setPhase
     * и save вернёт старую фазу, которая сама увидит «бюджет/последний
     * id исчерпан» и сойдёт без запросов (см. runDiscover/runCredits).
     */
    public void setPhase(String phase) {
        this.phase = phase;
        this.page = 0;
        this.lastId = 0;
    }

    public boolean isDone() {
        return DONE.equals(phase);
    }

    public void markDone() {
        this.phase = DONE;
    }

    public void recordRequest(boolean ok200, boolean was404) {
        requests++;
        if (was404) {
            missing404++;
        } else if (ok200) {
            ok++;
        }
    }

    public void bumpLines() {
        lines++;
    }

    public long lines() {
        return lines;
    }

    public void add429() {
        retry429++;
    }

    public void addRetry5xx() {
        retry5xx++;
    }

    public String mode() {
        return mode;
    }

    public String phase() {
        return phase;
    }

    public int page() {
        return page;
    }

    public void setPage(int page) {
        this.page = page;
    }

    public long lastId() {
        return lastId;
    }

    public void setLastId(long lastId) {
        this.lastId = lastId;
    }

    public int limit() {
        return limit;
    }

    public long requests() {
        return requests;
    }

    public long ok() {
        return ok;
    }

    public long missing404() {
        return missing404;
    }

    public long retry429() {
        return retry429;
    }

    public long retry5xx() {
        return retry5xx;
    }

    /**
     * Читает sidecar-список id ({@code type,id} по строке), возвращает
     * отсортированные id нужного типа (movie/tv). Файл дописывается
     * фазой discover/pool_persons; фаза credits сканирует его целиком
     * (десятки тысяч строк — миллисекунды).
     */
    public static List<Long> readIds(Path outJsonl, String mediaType) throws IOException {
        Path p = idsFile(outJsonl);
        List<Long> ids = new ArrayList<>();
        if (!Files.exists(p)) {
            return ids;
        }
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            int comma = line.indexOf(',');
            if (comma < 0) {
                continue;
            }
            if (mediaType.equals(line.substring(0, comma).trim())) {
                try {
                    ids.add(Long.parseLong(line.substring(comma + 1).trim()));
                } catch (NumberFormatException ignored) {
                    // обрыв хвоста при kill — пропускаем (строка неполная)
                }
            }
        }
        java.util.Collections.sort(ids);
        // дубли (перезапуск фазы) — убираем
        for (int i = ids.size() - 1; i > 0; i--) {
            if (ids.get(i).equals(ids.get(i - 1))) {
                ids.remove(i);
            }
        }
        return ids;
    }

    public static void appendId(Path outJsonl, String mediaType, long id) throws IOException {
        Path f = idsFile(outJsonl);
        if (f.getParent() != null) {
            Files.createDirectories(f.getParent()); // первый запуск: data/crawl ещё нет
        }
        Files.writeString(f, mediaType + "," + id + System.lineSeparator(),
                StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
    }
}
