package com.kinonit.etl;

import java.util.Arrays;

/**
 * CLI-вход ETL (джар etl/target/etl.jar).
 *
 * <p>Подкоманды (Q19: три main-класса + служебные проверки):
 * <ul>
 *   <li>{@code checkdb} — B0: подключение к Postgres по tools/.env + смоук
 *       CREATE/DROP (класс {@link com.kinonit.etl.db.CheckDb});</li>
 *   <li>{@code crawl} — B2: TMDB → JSONL (CrawlTmdb);</li>
 *   <li>{@code validate} — B2b: проверка JSONL-файла (ValidateCrawl);</li>
 *   <li>{@code load} — B2c: JSONL → Postgres (LoadCrawl);</li>
 *   <li>{@code findpair} — B3: найти пару в графе (PairEngine/FindPair).</li>
 * </ul>
 * Каждая подкоманда — отдельный main-класс (можно запускать из IDE);
 * диспетчер нужен для единого {@code java -jar etl/target/etl.jar …} (Q20).
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            usage();
            System.exit(2);
        }
        switch (args[0]) {
            case "checkdb" ->
                com.kinonit.etl.db.CheckDb.main(Arrays.copyOfRange(args, 1, args.length));
            case "crawl" ->
                com.kinonit.etl.crawl.CrawlTmdb.main(Arrays.copyOfRange(args, 1, args.length));
            case "validate" ->
                com.kinonit.etl.validate.ValidateCrawl.main(Arrays.copyOfRange(args, 1, args.length));
            case "load" ->
                com.kinonit.etl.load.LoadCrawl.main(Arrays.copyOfRange(args, 1, args.length));
            case "findpair" ->
                com.kinonit.etl.pair.FindPair.main(Arrays.copyOfRange(args, 1, args.length));
            default -> {
                System.err.println("Неизвестная подкоманда: " + args[0]);
                usage();
                System.exit(2);
            }
        }
    }

    private static void usage() {
        System.out.println("""
                Использование: java -jar etl/target/etl.jar <подкоманда> [аргументы]

                  checkdb   проверка подключения к Postgres (tools/.env) + смоук CREATE/DROP
                  crawl     TMDB → JSONL-файл (B2)
                  validate  проверка JSONL-файла краула (B2b): формат, дубли, сверка с .ids/.ckpt.json
                  load      JSONL → БД (B2c): MERGE-upserts в titles/persons/cast/crew/tmdb_raw
                  findpair  найти пару в графе (B3): d=2/3, D20, exclude, attempts
                """);
    }
}
