package com.kinonit.etl.env;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Конфигурация ETL: {@code tools/.env} (шаблон {@code tools/.env.example}).
 *
 * <p>Формат файла: {@code KEY=VALUE} по строке; комментарии {@code #};
 * значения в кавычках (одинарных/двойных) поддерживаются.
 *
 * <p>Приоритет: переменная окружения процесса (если непустая) &gt;
 * значение из {@code tools/.env} &gt; {@code null}.
 *
 * <p>Поиск файла: переменная окружения {@code KN_ENV_FILE} (абсолютный путь)
 * &gt; {@code tools/.env} в текущей папке &gt; вверх по дереву (до 5 уровней —
 * запуск из подкаталога репо).
 */
public final class Env {

    /** Ключ окружения: явный путь к файлу конфигурации (обходной путь для тестов/CI). */
    public static final String ENV_FILE_OVERRIDE = "KN_ENV_FILE";

    private final Map<String, String> file;
    private final Path path;

    private Env(Map<String, String> file, Path path) {
        this.file = file;
        this.path = path;
    }

    /** Загружает конфиг: если файл не найден — пустой (значения только из окружения). */
    public static Env load() {
        Optional<Path> p = locate();
        if (p.isEmpty()) {
            return new Env(Map.of(), null);
        }
        try {
            String content = Files.readString(p.get(), StandardCharsets.UTF_8);
            return new Env(parse(content), p.get());
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать " + p.get() + ": " + e.getMessage(), e);
        }
    }

    /** Путь к загруженному файлу (null, если файла не было). */
    public Path path() {
        return path;
    }

    /** Значение ключа: env-процесса &gt; файл; {@code null}, если нигде нет. */
    public String get(String key) {
        String fromProcess = System.getenv(key);
        if (fromProcess != null && !fromProcess.isBlank()) {
            return fromProcess.trim();
        }
        return file.get(key);
    }

    /** Как {@link #get}, с дефолтом. */
    public String get(String key, String defaultValue) {
        String v = get(key);
        return v == null || v.isBlank() ? defaultValue : v;
    }

    /** Ищет tools/.env: KN_ENV_FILE &gt; cwd/tools/.env &gt; вверх по дереву. */
    static Optional<Path> locate() {
        String override = System.getenv(ENV_FILE_OVERRIDE);
        if (override != null && !override.isBlank()) {
            return Optional.of(Paths.get(override.trim()));
        }
        Path dir = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 5 && dir != null; i++) {
            Path candidate = dir.resolve("tools").resolve(".env");
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
            dir = dir.getParent();
        }
        return Optional.empty();
    }

    /**
     * Разбор содержимого .env: KEY=VALUE, # комментарии, пустые строки,
     * CRLF/LF, значения в кавычках. Строки без «=» игнорируются
     * (предупреждение в stderr — опечатка не должна молча теряться).
     */
    static Map<String, String> parse(String content) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String rawLine : content.split("\\R", -1)) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                System.err.println("env: строка без «=», пропущена: " + line);
                continue;
            }
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (value.length() >= 2
                    && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                value = value.substring(1, value.length() - 1);
            }
            out.put(key, value);
        }
        return out;
    }
}
