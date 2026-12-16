package com.kinonit.etl.pair;

import com.kinonit.etl.env.Env;

import java.sql.Connection;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * B3: CLI — найти пару в графе (оффлайн-проверка движка, приёмка B3).
 *
 * <p>Использование:
 * <pre>
 *   java -jar etl/target/etl.jar findpair [--url JDBC] [--user U] [--pass P]
 *        [--d 2|3] [--exclude id,id,...] [--attempts N] [--today YYYY-MM-DD]
 * </pre>
 * Без --url — Postgres по tools/.env (PG*). Exit: 0 — пара найдена,
 * 1 — no_pair / ошибка БД, 2 — аргументы.
 *
 * <p>Это не API (B4) — только оффлайн-проверка SQL-движка: на dev-БД
 * можно посмотреть p95 и parity до написания Spring-сервера.
 */
public final class FindPair {

    private FindPair() {
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String[] args) {
        if (args.length == 0) {
            usage();
            return 2;
        }
        String url = null, user = null, pass = null;
        int d = 2, attempts = 50;
        Set<Long> exclude = new LinkedHashSet<>();
        LocalDate today = LocalDate.now();
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--url" -> url = req(args, ++i);
                    case "--user" -> user = req(args, ++i);
                    case "--pass" -> pass = req(args, ++i);
                    case "--d" -> d = Integer.parseInt(req(args, ++i));
                    case "--attempts" -> attempts = Integer.parseInt(req(args, ++i));
                    case "--exclude" -> {
                        for (String s : req(args, ++i).split(",")) {
                            String t = s.strip();
                            if (!t.isEmpty()) {
                                exclude.add(Long.parseLong(t));
                            }
                        }
                    }
                    case "--today" -> today = LocalDate.parse(req(args, ++i));
                    default -> throw new IllegalArgumentException("неизвестный аргумент: " + args[i]);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("[findpair] " + e.getMessage());
            usage();
            return 2;
        }
        if (d != 2 && d != 3) {
            System.err.println("[findpair] --d: 2 или 3");
            usage();
            return 2;
        }
        if (url == null) {
            Env env = Env.load();
            url = "jdbc:postgresql://" + env.get("PGHOST", "localhost") + ":"
                    + env.get("PGPORT", "5432") + "/" + env.get("PGDATABASE", "kinonit");
            user = env.get("PGUSER", "kinonit");
            pass = env.get("PGPASSWORD", "");
        }
        long t0 = System.nanoTime();
        try (Connection c = java.sql.DriverManager.getConnection(url, user, pass == null ? "" : pass)) {
            PairEngine e = new PairEngine(c, today);
            PairEngine.Pair p = e.findPair(d, exclude, attempts);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (p == null) {
                System.out.printf("[findpair] no_pair (d=%d, attempts=%d, %d мс)%n", d, attempts, ms);
                return 1;
            }
            System.out.printf("[findpair] a=%d b=%d d=%d path=%s (%d мс)%n",
                    p.a(), p.b(), d, p.path(), ms);
            return 0;
        } catch (Exception e) {
            System.err.println("[findpair] ОШИБКА: " + e);
            return 1;
        }
    }

    private static void usage() {
        System.err.println("использование: findpair [--url JDBC] [--user U] [--pass P]"
                + " [--d 2|3] [--exclude id,id,...] [--attempts N] [--today YYYY-MM-DD]");
    }

    private static String req(String[] a, int i) {
        if (i >= a.length) {
            throw new IllegalArgumentException("у аргумента нет значения: " + a[i - 1]);
        }
        return a[i];
    }
}
