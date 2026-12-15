package com.kinonit.etl.validate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kinonit.etl.crawl.Checkpoint;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * B2b — проверка JSONL-файла краула (без сети, без БД).
 *
 * <p>Что проверяется:
 * <ol>
 *   <li>формат каждой строки: валидный JSON (строго UTF-8), поля
 *       {@code type/endpoint/tmdb_id/media_type/fetched_at/payload};</li>
 *   <li>инварианты по типам: discover — {@code tmdb_id=0}, payload.results[]
 *       и page==странице в endpoint; credits — {@code payload.id == tmdb_id},
 *       массивы cast/crew;</li>
 *   <li>дубли: credits — (type, tmdb_id); discover — (type, endpoint);</li>
 *   <li>сверка с sidecar {@code .ids}: строк credits ⊆ ids; при
 *       {@code phase=done} — ids без строк (кандидаты на 404/недокрутку);</li>
 *   <li>сверка с sidecar {@code .ckpt.json}: lines, requests = ok + 404,
 *       phase (не done → предупреждение «прогон не завершён»).
 * </ol>
 *
 * <p>Exit codes: 0 — OK (предупреждения допустимы); 1 — ошибки; 2 — аргументы.
 */
public final class ValidateCrawl {

    private static final Set<String> TYPES = Set.of(
            "discover_movie", "discover_tv",
            "movie_credits", "tv_credits",
            "person_movie_credits", "person_tv_credits");

    private static final Pattern PAGE_IN_ENDPOINT = Pattern.compile("page=(\\d+)");
    private static final ObjectMapper M = new ObjectMapper();

    private ValidateCrawl() {
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String[] args) {
        if (args.length != 1) {
            usage();
            return 2;
        }
        Path file = Paths.get(args[0]);
        if (!Files.isRegularFile(file)) {
            System.err.println("[validate] нет файла: " + file);
            usage();
            return 2;
        }
        Result r;
        try {
            r = validate(file);
        } catch (IOException e) {
            System.err.println("[validate] ошибка чтения: " + e);
            return 1;
        }
        print(r);
        return r.errors.isEmpty() ? 0 : 1;
    }

    /** Ядро проверки (без вывода в консоль) — удобно для тестов. */
    static Result validate(Path file) throws IOException {
        Result r = new Result();
        r.file = file;
        r.sizeBytes = Files.size(file);

        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                r.lines++;
                checkLine(r, line, r.lines);
            }
        } catch (MalformedInputException e) {
            r.errors.add("строка " + r.lines + ": некорректная UTF-8-кодировка");
        }

        if (r.lines == 0) {
            r.errors.add("файл пуст (0 строк)");
            return r;
        }

        readCheckpoint(r);
        readIds(r);
        crossCheckIds(r);
        crossCheckCheckpoint(r);
        return r;
    }

    // ------------------------------------------------------------- строка --

    private static void checkLine(Result r, String line, long n) {
        if (line.isBlank()) {
            r.errors.add("строка " + n + ": пустая строка");
            return;
        }
        JsonNode o;
        try {
            o = M.readTree(line);
        } catch (JsonProcessingException e) {
            r.errors.add("строка " + n + ": не JSON (" + shortMsg(e) + ")");
            return;
        }
        if (!o.isObject()) {
            r.errors.add("строка " + n + ": не объект");
            return;
        }
        String type = o.path("type").asText("");
        String endpoint = o.path("endpoint").asText("");
        boolean hasId = o.path("tmdb_id").isIntegralNumber();
        long tmdbId = o.path("tmdb_id").asLong(-1);
        JsonNode mediaNode = o.get("media_type");
        String fetchedAt = o.path("fetched_at").asText("");
        JsonNode payload = o.get("payload");

        if (!TYPES.contains(type)) {
            r.errors.add("строка " + n + ": неизвестный type '" + type + "'");
            return;
        }
        if (endpoint.isBlank()) {
            r.errors.add("строка " + n + ": пустой endpoint");
        }
        if (!hasId || tmdbId < 0) {
            r.errors.add("строка " + n + ": tmdb_id отсутствует/не целое");
            return;
        }
        if (mediaNode == null || !mediaNode.isTextual()) {
            r.errors.add("строка " + n + ": media_type отсутствует/не строка");
        }
        try {
            Instant t = Instant.parse(fetchedAt);
            r.fetchedMin = r.fetchedMin == null ? fetchedAt : r.fetchedMin;
            r.fetchedMax = fetchedAt;
        } catch (Exception e) {
            r.errors.add("строка " + n + ": fetched_at не ISO-8601: '" + fetchedAt + "'");
        }
        if (payload == null || !payload.isObject()) {
            r.errors.add("строка " + n + ": payload отсутствует/не объект");
            return;
        }

        boolean discover = type.startsWith("discover_");
        if (discover) {
            if (tmdbId != 0) {
                r.errors.add("строка " + n + ": discover с tmdb_id != 0 (" + tmdbId + ")");
            }
            if (!payload.path("results").isArray()) {
                r.errors.add("строка " + n + ": discover без payload.results[]");
            }
            JsonNode pg = payload.path("page");
            if (!pg.isIntegralNumber()) {
                r.errors.add("строка " + n + ": discover без payload.page");
            } else {
                Matcher m = PAGE_IN_ENDPOINT.matcher(endpoint);
                if (m.find() && Long.parseLong(m.group(1)) != pg.asLong()) {
                    r.errors.add("строка " + n + ": page в endpoint ("
                            + m.group(1) + ") != payload.page (" + pg.asLong() + ")");
                }
            }
            String dKey = type + "|" + endpoint;
            if (r.seenDiscover.add(dKey)) {
            } else {
                r.dupDiscover++;
                r.errors.add("строка " + n + ": дубль discover " + endpoint
                        + " (уже на строке " + r.firstLineOf.getOrDefault(dKey, 0L) + ")");
            }
            r.firstLineOf.putIfAbsent(dKey, n);
            r.byType.merge(type, 1L, Long::sum);
            return;
        }

        // credits (movie/tv/person)
        long payloadId = payload.path("id").asLong(-1);
        if (tmdbId <= 0) {
            r.errors.add("строка " + n + ": credits с tmdb_id <= 0");
            return;
        }
        if (payloadId != tmdbId) {
            r.errors.add("строка " + n + ": payload.id (" + payloadId
                    + ") != tmdb_id (" + tmdbId + ")");
        }
        if (!payload.path("cast").isArray() || !payload.path("crew").isArray()) {
            r.errors.add("строка " + n + ": credits без cast[]/crew[]");
        }
        String cKey = type + "|" + tmdbId;
        if (!r.seenCredits.add(cKey)) {
            r.dupCredits++;
            r.errors.add("строка " + n + ": дубль credits " + type + " id=" + tmdbId
                    + " (уже на строке " + r.firstLineOf.getOrDefault(cKey, 0L) + ")");
        }
        r.firstLineOf.putIfAbsent(cKey, n);
        r.byType.merge(type, 1L, Long::sum);

        switch (type) {
            case "movie_credits" -> {
                r.creditsMovie++;
                r.creditsMovieIds.add(tmdbId);
            }
            case "tv_credits" -> {
                r.creditsTv++;
                r.creditsTvIds.add(tmdbId);
            }
            case "person_movie_credits" -> r.personMovieLines++;
            case "person_tv_credits" -> r.personTvLines++;
            default -> {
            }
        }
        // тайтлы из person-credits должны быть в .ids того же media
        for (String arrName : new String[]{"cast", "crew"}) {
            for (JsonNode c : payload.path(arrName)) {
                if (c.hasNonNull("id")) {
                    long tid = c.get("id").asLong();
                    if (type.endsWith("movie_credits")) {
                        r.personMovieTitles.add(tid);
                    } else {
                        r.personTvTitles.add(tid);
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------- sidecar --

    private static void readCheckpoint(Result r) {
        Path ck = Checkpoint.ckptFile(r.file);
        if (!Files.isRegularFile(ck)) {
            return;
        }
        Checkpoint c;
        try {
            c = Checkpoint.load(r.file);
        } catch (IOException e) {
            r.warnings.add("ckpt: файл " + ck.getFileName() + " не читается: " + e);
            return;
        }
        if (c == null) {
            r.warnings.add("ckpt: файл " + ck.getFileName() + " не читается как checkpoint");
            return;
        }
        r.hasCkpt = true;
        r.ckptPhase = c.phase();
        r.ckptMode = c.mode();
        r.ckptLimit = c.limit();
        r.ckptLines = c.lines();
        r.ckptRequests = c.requests();
        r.ckptOk = c.ok();
        r.ckpt404 = c.missing404();
    }

    private static void readIds(Result r) {
        Path ids = Checkpoint.idsFile(r.file);
        if (!Files.isRegularFile(ids)) {
            return;
        }
        r.hasIds = true;
        try {
            for (String line : Files.readAllLines(ids, StandardCharsets.UTF_8)) {
                int comma = line.indexOf(',');
                if (comma < 0) {
                    continue;
                }
                String media = line.substring(0, comma).trim();
                long id;
                try {
                    id = Long.parseLong(line.substring(comma + 1).trim());
                } catch (NumberFormatException e) {
                    r.warnings.add("ids: неполная строка: '" + line + "'");
                    continue;
                }
                switch (media) {
                    case "movie" -> {
                        r.idsMovieRaw++;
                        r.idsMovie.add(id);
                    }
                    case "tv" -> {
                        r.idsTvRaw++;
                        r.idsTv.add(id);
                    }
                    default -> r.warnings.add("ids: неизвестный media '" + media + "'");
                }
            }
        } catch (IOException e) {
            r.warnings.add("ids: ошибка чтения: " + e);
        }
    }

    /** credits ⊆ ids (всегда); при done — ids без строк (404/недокрутка). */
    private static void crossCheckIds(Result r) {
        if (!r.hasIds) {
            r.warnings.add("нет sidecar .ids — сверка с id пропущена");
            return;
        }
        long orphanMovie = r.creditsMovieIds.stream().filter(i -> !r.idsMovie.contains(i)).count();
        long orphanTv = r.creditsTvIds.stream().filter(i -> !r.idsTv.contains(i)).count();
        if (orphanMovie > 0) {
            r.errors.add("ids: movie_credits — строк с id, отсутствующим в .ids: " + orphanMovie);
        }
        if (orphanTv > 0) {
            r.errors.add("ids: tv_credits — строк с id, отсутствующим в .ids: " + orphanTv);
        }
        if (r.hasCkpt && "done".equals(r.ckptPhase)) {
            // покрыты = строки credits + тайтлы из person-строк (dev-subset)
            Set<Long> coveredMovie = new HashSet<>(r.creditsMovieIds);
            coveredMovie.addAll(r.personMovieTitles);
            Set<Long> coveredTv = new HashSet<>(r.creditsTvIds);
            coveredTv.addAll(r.personTvTitles);
            long missingMovie = r.idsMovie.stream().filter(i -> !coveredMovie.contains(i)).count();
            long missingTv = r.idsTv.stream().filter(i -> !coveredTv.contains(i)).count();
            if (missingMovie > 0) {
                r.warnings.add("ids: " + missingMovie + " movie-id без строки credits"
                        + " (404 по чекпоинту: " + r.ckpt404 + ") — проверить недокрутку");
            }
            if (missingTv > 0) {
                r.warnings.add("ids: " + missingTv + " tv-id без строки credits"
                        + " (404 по чекпоинту: " + r.ckpt404 + ") — проверить недокрутку"
                        + " (фаза credits_tv)");
            }
        }
    }

    private static void crossCheckCheckpoint(Result r) {
        if (!r.hasCkpt) {
            r.warnings.add("нет sidecar .ckpt.json — сверка счётчиков пропущена");
            return;
        }
        if (r.ckptLines != r.lines) {
            r.errors.add("ckpt: lines=" + r.ckptLines + ", в файле " + r.lines);
        }
        if (r.ckptRequests != r.ckptOk + r.ckpt404) {
            r.errors.add("ckpt: requests=" + r.ckptRequests + " != ok(" + r.ckptOk
                    + ") + 404(" + r.ckpt404 + ")");
        }
        if (!"done".equals(r.ckptPhase)) {
            r.warnings.add("ckpt: прогон НЕ завершён (phase=" + r.ckptPhase
                    + ") — данные могут быть неполными");
        }
        if ("bulk".equals(r.ckptMode) && r.ckptLimit > 0
                && r.creditsMovie > r.ckptLimit) {
            r.warnings.add("ckpt: movie_credits=" + r.creditsMovie
                    + " > limit=" + r.ckptLimit);
        }
    }

    // --------------------------------------------------------------- вывод --

    static void print(Result r) {
        StringBuilder sb = new StringBuilder();
        sb.append("[validate] ").append(r.file).append('\n');
        sb.append(String.format("  файл: %d строк, %.1f MB%n", r.lines, r.sizeBytes / 1048576.0));
        sb.append("  типы: ").append(fmtTypes(r.byType)).append('\n');
        if (r.fetchedMin != null) {
            sb.append("  fetched_at: ").append(r.fetchedMin).append(" → ").append(r.fetchedMax)
                    .append(" (UTC)\n");
        }
        sb.append("  дубли: credits=").append(r.dupCredits)
                .append(", discover=").append(r.dupDiscover).append('\n');
        if (r.hasIds) {
            sb.append("  ids: movie=").append(r.idsMovie.size())
                    .append(" (raw ").append(r.idsMovieRaw).append(", кредитов ")
                    .append(r.creditsMovie).append("), tv=").append(r.idsTv.size())
                    .append(" (raw ").append(r.idsTvRaw).append(", кредитов ")
                    .append(r.creditsTv).append(')');
            if (r.personMovieLines > 0 || r.personTvLines > 0) {
                sb.append(", person-строк: movie=").append(r.personMovieLines)
                        .append(", tv=").append(r.personTvLines);
            }
            sb.append('\n');
        }
        if (r.hasCkpt) {
            sb.append(String.format(
                    "  ckpt: mode=%s phase=%s lines=%d (%s) requests=%d = ok %d + 404 %d (%s)%n",
                    r.ckptMode, r.ckptPhase, r.ckptLines,
                    r.ckptLines == r.lines ? "✓" : "≠ файла",
                    r.ckptRequests, r.ckptOk, r.ckpt404,
                    r.ckptRequests == r.ckptOk + r.ckpt404 ? "✓" : "≠"));
        }
        for (String w : r.warnings) {
            sb.append("  ВНИМАНИЕ: ").append(w).append('\n');
        }
        for (String e : r.errors) {
            sb.append("  ОШИБКА: ").append(e).append('\n');
        }
        if (r.errors.isEmpty()) {
            sb.append("[validate] РЕЗУЛЬТАТ: OK (предупреждений: ")
                    .append(r.warnings.size()).append(")\n");
        } else {
            sb.append("[validate] РЕЗУЛЬТАТ: ").append(r.errors.size())
                    .append(" ошибок, ").append(r.warnings.size()).append(" предупреждений\n");
        }
        System.out.print(sb);
    }

    private static String fmtTypes(Map<String, Long> byType) {
        if (byType.isEmpty()) {
            return "(нет)";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : byType.entrySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        if (m == null) {
            return e.getClass().getSimpleName();
        }
        int nl = m.indexOf('\n');
        return nl > 0 ? m.substring(0, nl) : m;
    }

    private static void usage() {
        System.out.println("""
                Использование: java -jar etl/target/etl.jar validate <файл.jsonl>

                Проверяет: формат строк, инварианты типов, дубли,
                сверку с sidecar-файлами <файл>.ids и <файл>.ckpt.json.
                Exit: 0 — OK (предупреждения допустимы), 1 — ошибки, 2 — аргументы.
                """);
    }

    /** Результаты проверки (для print и тестов). */
    static final class Result {
        Path file;
        final List<String> errors = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        long sizeBytes;
        long lines;
        final Map<String, Long> byType = new TreeMap<>();
        final Map<String, Long> firstLineOf = new HashMap<>();
        final Set<String> seenCredits = new HashSet<>();
        final Set<String> seenDiscover = new HashSet<>();
        long dupCredits;
        long dupDiscover;
        int creditsMovie;
        int creditsTv;
        long personMovieLines;
        long personTvLines;
        final Set<Long> creditsMovieIds = new HashSet<>();
        final Set<Long> creditsTvIds = new HashSet<>();
        final Set<Long> personMovieTitles = new HashSet<>();
        final Set<Long> personTvTitles = new HashSet<>();
        String fetchedMin;
        String fetchedMax;
        boolean hasCkpt;
        String ckptMode;
        String ckptPhase;
        int ckptLimit;
        long ckptLines;
        long ckptRequests;
        long ckptOk;
        long ckpt404;
        boolean hasIds;
        long idsMovieRaw;
        long idsTvRaw;
        final Set<Long> idsMovie = new HashSet<>();
        final Set<Long> idsTv = new HashSet<>();
    }
}
