package com.kinonit.etl.crawl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Файл стартового пула персон (dev-подмножество, Q18 ступень 2):
 * CSV {@code tmdb_id,name,movies_in_sample} (заголовок опционален),
 * дубли исключаются, порядок — по возрастанию id (детерминированный resume).
 * Пример: {@code tools/start_pool_130.csv} (пул 117).
 */
public final class PoolFile {

    private PoolFile() {
    }

    public static List<Long> readPersonIds(Path csv) throws IOException {
        Set<Long> ids = new LinkedHashSet<>();
        for (String line : Files.readAllLines(csv, StandardCharsets.UTF_8)) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                continue;
            }
            int comma = s.indexOf(',');
            String first = (comma < 0 ? s : s.substring(0, comma)).trim();
            try {
                ids.add(Long.parseLong(first));
            } catch (NumberFormatException ignored) {
                // заголовок ("tmdb_id,name,...") или мусорная строка
            }
        }
        List<Long> list = new ArrayList<>(ids);
        Collections.sort(list);
        return list;
    }
}
