package com.kinonit.etl.crawl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * JSONL-sink (Q14): одна строка = один ответ TMDB
 * {@code {type, endpoint, tmdb_id, media_type, fetched_at, payload}}.
 *
 * <p>Долговечность при kill: {@link #append} делает flush после каждой
 * строки; чекпоинт пишется ПОСЛЕ flush строки, поэтому при возобновлении
 * файл может содержать до одной строки «впереди» чекпоинта — это не
 * ошибка (перезапись дубля на load — идемпотентный upsert), но хвост
 * может быть обрван (kill -9 до записи \n): {@link #repairTail}
 * обрезает файл до последнего валидного конца строки.
 */
public final class JsonlSink implements AutoCloseable {

    private static final ObjectMapper M = new ObjectMapper();

    private final Path file;
    private final BufferedWriter w;

    private JsonlSink(Path file, BufferedWriter w) {
        this.file = file;
        this.w = w;
    }

    /** Открывает файл в режиме дозаписи; создаёт вместе с каталогами. */
    public static JsonlSink open(Path file) throws IOException {
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return new JsonlSink(file, w);
    }

    /**
     * Обрезает хвост до последнего '\n' (обрванная последняя строка).
     * Читает только хвост (до {@value #TAIL_SCAN_BYTES} байт) — файл в 15–25 ГБ
     * целиком НЕ грузится. Возвращает true, если что-то обрезано.
     */
    static final int TAIL_SCAN_BYTES = 8 * 1024 * 1024;

    public static boolean repairTail(Path file) throws IOException {
        if (!Files.exists(file)) {
            return false;
        }
        long size = Files.size(file);
        if (size == 0) {
            return false;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.seek(size - 1);
            if (raf.readByte() == '\n') {
                return false; // файл заканчивается целой строкой
            }
            long from = Math.max(0, size - TAIL_SCAN_BYTES);
            long keep;
            while (true) {
                int len = (int) (size - from);
                byte[] tail = new byte[len];
                raf.seek(from);
                raf.readFully(tail);
                int lastNl = -1;
                for (int i = len - 1; i >= 0; i--) {
                    if (tail[i] == '\n') {
                        lastNl = i;
                        break;
                    }
                }
                if (lastNl >= 0) {
                    keep = from + lastNl + 1;
                    break;
                }
                if (from == 0) {
                    keep = 0; // весь файл — одна обрванная строка
                    break;
                }
                from = Math.max(0, from - TAIL_SCAN_BYTES); // строка > окна — расширять
            }
            if (keep >= size) {
                return false;
            }
            raf.setLength(keep);
            return true;
        }
    }

    /**
     * Запись одного ответа TMDB.
     *
     * @param type       логический тип: discover_movie | discover_tv |
     *                   movie_credits | tv_credits | person_movie_credits |
     *                   person_tv_credits
     * @param endpoint   путь TMDB, напр. {@code movie/123/credits}
     * @param tmdbId   id тайтла/персоны (0, если нет — напр. discover-страница)
     * @param mediaType  "movie" | "tv" | "" (неизвестно/не применимо)
     * @param payload    сырой ответ TMDB (null не допускается — 404 не пишем)
     */
    public void append(String type, String endpoint, long tmdbId, String mediaType,
                       JsonNode payload) throws IOException {
        ObjectNode line = M.createObjectNode();
        line.put("type", type);
        line.put("endpoint", endpoint);
        line.put("tmdb_id", tmdbId);
        line.put("media_type", mediaType);
        line.put("fetched_at", Instant.now().toString());
        line.set("payload", payload);
        w.write(M.writeValueAsString(line));
        w.newLine();
        w.flush();
    }

    public Path file() {
        return file;
    }

    @Override
    public void close() throws IOException {
        w.close();
    }

    /** Тестовый helper: строка из записи (для юнит-тестов формата). */
    static String formatLine(String type, String endpoint, long tmdbId,
                             String mediaType, JsonNode payload, String fetchedAt)
            throws IOException {
        ObjectNode line = M.createObjectNode();
        line.put("type", type);
        line.put("endpoint", endpoint);
        line.put("tmdb_id", tmdbId);
        line.put("media_type", mediaType);
        line.put("fetched_at", fetchedAt);
        line.set("payload", payload);
        return M.writeValueAsString(line);
    }

    /** Тестовый helper: парсинг строки. */
    public static Map<String, Object> parseLine(String json) throws IOException {
        JsonNode n = M.readTree(json);
        Map<String, Object> m = new HashMap<>();
        m.put("type", n.path("type").asText());
        m.put("endpoint", n.path("endpoint").asText());
        m.put("tmdb_id", n.path("tmdb_id").asLong());
        m.put("media_type", n.path("media_type").asText());
        m.put("fetched_at", n.path("fetched_at").asText());
        m.put("payload", n.path("payload"));
        return m;
    }
}
