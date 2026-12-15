package com.kinonit.etl.crawl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * TMDB v3 HTTP-клиент (B2). Поведение по спеке §3: ретраи, 429-бэкофф,
 * стоп на массовом сбое.
 *
 * <ul>
 *   <li>базовый темп — {@value #BASE_INTERVAL_MS} мс между запросами
 *       (~1/с ≈ 55 запросов/мин; TMDB-лимит 50/10с — с запасом,
 *       полный bulk ≈ 750 тыс. запросов ≈ 22–24 ч, как в спеке §7);</li>
 *   <li>429 — сон {@value #RETRY_AFTER_DEFAULT_MS} мс (или заголовок
 *       Retry-After, если есть), до {@value #MAX_429} повторных;</li>
 *   <li>5xx/сеть — экспоненциальный бэкофф 2/4/8 с, до 3 попыток;</li>
 *   <li>404 — НЕ ошибка: {@link #get} вернёт null (тайтл удалён/скрыт);</li>
 *   <li>{@value #HARD_FAILURE_LIMIT} последовательных твёрдых сбоев
 *       (5xx/сеть после ретраев) — стоп краула (System.exit(4));
 *       resume позже без повторных запросов (чекпоинт).</li>
 * </ul>
 */
public final class TmdbClient implements AutoCloseable {

    public static final String BASE_URL = "https://api.themoviedb.org/3";
    static final long BASE_INTERVAL_MS = 1100;
    static final long RETRY_AFTER_DEFAULT_MS = 10_000;
    static final int MAX_429 = 10;
    static final int MAX_RETRY_5XX = 3;
    static final int HARD_FAILURE_LIMIT = 20;
    static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);

    private final String apiKey;
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final ProgressListener progress;
    private final AtomicLong lastRequestMs = new AtomicLong(0);
    private int consecutiveHardFailures = 0;
    private int attempts5xx = 0;
    private long total429 = 0;
    private long totalRetries = 0;

    /** Прогресс/счётчики для лога (CrawlTmdb пишет строки состояния). */
    public interface ProgressListener {
        void on429(long total);
        void onHardFailure(int consecutive);
    }

    public TmdbClient(String apiKey, ProgressListener progress) {
        this(apiKey, progress, HttpClient.newHttpClient());
    }

    TmdbClient(String apiKey, ProgressListener progress, HttpClient http) {
        this.apiKey = apiKey;
        this.progress = progress == null ? new ProgressListener() {
            public void on429(long t) { }
            public void onHardFailure(int c) { }
        } : progress;
        this.http = http;
        this.mapper = new ObjectMapper();
    }

    /**
     * GET по пути TMDB (напр. {@code movie/123/credits}) с общими
     * параметрами {@code language=ru} и {@code include_image_language=ru,en}
     * (задача B2). Возвращает null при 404. Бросает
     * {@link CrawlAbortedException} при массовом сбое.
     */
    public JsonNode get(String path, Map<String, String> extraParams) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("api_key", apiKey);
        params.put("language", "ru");
        params.put("include_image_language", "ru,en");
        if (extraParams != null) {
            params.putAll(extraParams);
        }
        String url = BASE_URL + "/" + path + "?" + encode(params);

        int attempts429 = 0;
        int attempts5xx = 0;
        while (true) {
            throttle();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(HTTP_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> resp;
            try {
                resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                if (!retry5xx("сеть: " + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage()))) {
                    throw new CrawlAbortedException(
                            "Массовый сбой сети (" + consecutiveHardFailures
                                    + " за подряд). Стоп; resume позже тем же аргументом.", e);
                }
                continue;
            }
            int code = resp.statusCode();
            if (code == 200) {
                consecutiveHardFailures = 0;
                attempts5xx = 0;
                return mapper.readTree(resp.body());
            }
            if (code == 404) {
                consecutiveHardFailures = 0;
                return null;
            }
            if (code == 429) {
                total429++;
                progress.on429(total429);
                if (attempts429++ >= MAX_429) {
                    throw new CrawlAbortedException(
                            "429: " + attempts429 + " повторов подряд — лимит TMDB. Стоп; resume позже.");
                }
                long sleepMs = retryAfterMs(resp, RETRY_AFTER_DEFAULT_MS);
                totalRetries++;
                sleep(sleepMs);
                continue;
            }
            if (code >= 500) {
                if (!retry5xx("HTTP " + code)) {
                    throw new CrawlAbortedException(
                            "Массовый сбой (" + consecutiveHardFailures + " за подряд, последний: HTTP "
                                    + code + "). Стоп; resume позже тем же аргументом.");
                }
                continue;
            }
            // 401 (ключ), 400 и т.п. — не ретраим: это настройка, а не случайность.
            throw new CrawlAbortedException(
                    "TMDB HTTP " + code + " (не ретраим): " + trim(resp.body()));
        }
    }

    /** 5xx/сеть: до MAX_RETRY_5XX попыток, бэкофф 2/4/8 с. true — повторить. */
    private boolean retry5xx(String why) throws InterruptedException {
        if (attempts5xx < MAX_RETRY_5XX) {
            totalRetries++;
            sleep(2000L * (1L << attempts5xx));
            attempts5xx++;
            return true;
        }
        consecutiveHardFailures++;
        if (consecutiveHardFailures == 1) {
            // первый сбой — пишем реальную причину (сеть/VPN/таймаут),
            // дальше слушатель печатает только счётчик
            System.err.println("  причина первого сбоя: " + why);
        }
        progress.onHardFailure(consecutiveHardFailures);
        if (consecutiveHardFailures >= HARD_FAILURE_LIMIT) {
            return false;
        }
        // единичные срывы до порога — сбрасываем счётчик 5xx и пробуем дальше
        attempts5xx++;
        return true;
    }

    private void throttle() throws InterruptedException {
        long now = System.currentTimeMillis();
        long wait = lastRequestMs.get() + BASE_INTERVAL_MS - now;
        if (wait > 0) {
            Thread.sleep(wait);
        }
        lastRequestMs.set(System.currentTimeMillis());
    }

    private static long retryAfterMs(HttpResponse<String> resp, long dflt) {
        String v = resp.headers().firstValue("Retry-After").orElse(null);
        if (v != null) {
            try {
                return Math.max(1000, Long.parseLong(v.trim()) * 1000);
            } catch (NumberFormatException ignored) {
                // не число — дефолт
            }
        }
        return dflt;
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    private void sleep(long ms) throws InterruptedException {
        Thread.sleep(ms);
    }

    private static String encode(Map<String, String> p) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
              .append('=')
              .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    public long total429() {
        return total429;
    }

    public long totalRetries() {
        return totalRetries;
    }

    @Override
    public void close() {
        // HttpClient без ресурсов, требующих закрытия (JDK: не закрывает socket-пул явно)
    }

    /** Массовый сбой / превышение лимитов — остановка краула (exit 4). */
    public static final class CrawlAbortedException extends RuntimeException {
        public CrawlAbortedException(String message) {
            super(message);
        }

        public CrawlAbortedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
