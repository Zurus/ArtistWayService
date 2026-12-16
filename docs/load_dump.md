# Инструкция: база данных и загрузка данных (КиноНить)

> Как поднять Postgres и загрузить в него краул. Две параллельные истории:
> **A. Основной путь** — JSONL-файл краула → `load` (загружать именно так;
> это конвейер из `docs/backend_debugging.md` B2c).
> **B. Dump** — бэкап/восстановление (pg_dump/pg_restore) и загрузка чужого
> дампа. Дамп — это «картинка» всей БД, а не способ первичной загрузки.

Согласовано: Q29 (docker-compose для dev-Postgres; кавычки `"cast"`/`"key"`/
`"value"` — в самом `0001_init.sql`, оба диалекта PG/H2).

---

## 0. Что уже есть в репо

| Файл | Что делает |
|---|---|
| `server/migrations/0001_init.sql` | Схема v1.3, идемпотентна (`IF NOT EXISTS`), двойной диалект PG 15+ / H2 |
| `docker-compose.yml` | Готовый Postgres 16 (БД/юзер `kinonit`, порт 5432, volume, папка `./dumps` смонтирована) |
| `etl/target/etl.jar` | CLI: `checkdb \| crawl \| validate \| load` |
| `tools/.env` | `PGHOST/PGPORT/PGDATABASE/PGUSER/PGPASSWORD` (совпадает с docker-compose) |

Сборка jar (если нет или устарел):

```bat
set JAVA_HOME=C:\tools\jdk-21
mvnw.cmd -s .mvn/settings.xml package -q
```

---

## 1. Поднять Postgres

### Вариант 1 — Docker (рекомендуется, если Docker есть)

```bat
cd D:\study\ArtistWayService
docker compose up -d
docker compose ps        # db → healthy
```

БД `kinonit`, юзер `kinonit`, пароль `kinonit`, порт `5432` — ровно то, что
в `tools/.env`, ничего редактировать не нужно.
Остановить: `docker compose down`. Уничтожить БД: `docker compose down -v`.

### Вариант 2 — нативная установка (Windows)

PostgreSQL 16 (installer с enterpriseDB.com), порт 5432. Один раз:

```sql
CREATE USER kinonit WITH PASSWORD 'kinonit' CREATEDB;
CREATE DATABASE kinonit OWNER kinonit;
```

Дальше ничего в БД **не создавать руками** — схему применяет `load --migrate`
(или `psql -f`, см. §2.2).

### Проверка (оба варианта)

```bat
C:\tools\jdk-21\bin\java -jar etl\target\etl.jar checkdb
```

Ожидается: соединение ок + таблица `checkdb_smoke`. Если `SQLState 08001` —
Postgres не запущен/порт занят (на этом ПК остатки старых установок PG 9.6/12
не используют порт; если 5432 занят чужим — смените порт в compose и в
`tools/.env`).

---

## 2. Загрузка JSONL-краула (основной путь)

Файлы краула: `data/crawl/*.jsonl` (smoke / dev_subset / bulk) — их создаёт
`crawl` (запускает пользователь, Q24) на машине с доступом к TMDB.

### 2.1. Проверка файла (без БД, обязательно)

```bat
C:\tools\jdk-21\bin\java -jar etl\target\etl.jar validate data\crawl\dev_subset.jsonl
```

`exit 0` (предупреждения допустимы) → дальше. `exit 1` — файл не грузить.

### 2.2. Загрузка в БД (создаёт схему + грузит)

```bat
C:\tools\jdk-21\bin\java -jar etl\target\etl.jar load --migrate server\migrations\0001_init.sql data\crawl\dev_subset.jsonl
```

- `--migrate` — применить `0001_init.sql` (идемпотентно: повторный прогон
  безопасен, существующие таблицы не трогаются).
- Без `--url` — подключение из `tools/.env` (`PG*`).
- Перезапуск по тому же файлу — **идемпотентен** (upsert'ы, дублей не будет).
- Вывод: `[load] строк файла: N; в БД: titles …, persons …, cast …, crew …,
  tmdb_raw …` + «ГОТОВО».

Схема отдельно (если хочется руками/psql):

```bash
psql "postgresql://kinonit:kinonit@localhost:5432/kinonit" \
     -v ON_ERROR_STOP=1 -f server/migrations/0001_init.sql
```

### 2.3. Контрольные цифры

```sql
SELECT (SELECT count(*) FROM titles),
       (SELECT count(*) FROM persons),
       (SELECT count(*) FROM "cast"),
       (SELECT count(*) FROM crew),
       (SELECT count(*) FROM tmdb_raw);
```

Повторный `load` тем же файлом → числа **не меняются**.

Смоук-ориентир (debuggin/crawl/smoke.jsonl): titles 219, persons 36 111,
cast 11 207, crew 39 060, tmdb_raw 210.

---

## 3. Dump (бэкап / восстановление / чужой дамп)

Формат: **custom** (`pg_dump -Fc`) — компактнее, параллельный restore.
Папка для дампов: `D:\study\ArtistWayService\dumps` (в docker-варианте она
смонтинрована в контейнер как `/dumps`).

### 3.1. Сделать дамп

```bat
:: Docker-вариант (из репо, Windows):
docker compose exec -T db pg_dump -U kinonit kinonit -Fc > dumps\kinonit_2026-12-16.dump

:: Нативный Postgres (из пsql-папки или PATH):
pg_dump -h localhost -U kinonit -Fc kinonit > dumps\kinonit_2026-12-16.dump
```

Размер ≈ размер БД (сжатие). Дамп **в git не коммитить** (`dumps/` в
`.gitignore`; для bulk это будет гигабайты).

### 3.2. Загрузить дамп в (пустую) БД — pg_restore

```bat
:: Docker-вариант, файл лежит в dumps\ (виден контейнеру как /dumps/…):
docker compose exec db pg_restore -U kinonit -d kinonit --clean --if-exists -f /dumps/kinonit_2026-12-16.dump

:: Нативный:
pg_restore -h localhost -U kinonit -d kinonit --clean --if-exists -f dumps\kinonit_2026-12-16.dump
```

- `--clean --if-exists` — сбросить существующие таблицы перед восстановлением.
- В пустую БД (сразу после `up`) те же флаги безопасны.
- `pg_restore` сам находит схемы/индексы/данные; миграцию separately не
  применять.

### 3.3. SQL-дамп (plain text, если нужен «файлом SQL»)

Создать: `pg_dump -h localhost -U kinonit kinonit > dumps\kinonit.sql`
Загрузить: `psql "postgresql://kinonit:kinonit@localhost:5432/kinonit" -v ON_ERROR_STOP=1 -f dumps\kinonit.sql`
(docker: `docker compose exec -T db psql -U kinonit kinonit < dumps\kinonit.sql`
не сработает из Windows-консоли напрямую — используйте `docker cp` или
`exec -T … psql … < файл` из WSL/bash).

### 3.4. Чужой/готовый дамп

1. Положить файл в `D:\study\ArtistWayService\dumps\`.
2. Убедиться, что Postgres запущен (§1) и БД `kinonit` пуста (свежий `up`
   или `docker compose down -v && docker compose up -d`).
3. `pg_restore` (§3.2).
4. Проверить §2.3.

---

## 4. Типовые ошибки

| Симптом | Причина / решение |
|---|---|
| `SQLState 08001` в `checkdb`/`load` | Postgres не запущен: `docker compose up -d` (или сервис). Порт занят чужим PG — сменить в compose + `tools/.env`. |
| `password authentication failed` | Пароль в `tools/.env` ≠ пароль в БД. В docker — всегда `kinonit`. |
| `relation "persons" does not exist` | Схема не применена: добавить `--migrate server\migrations\0001_init.sql` (или psql -f). |
| `syntax error at or near "cast"` (старые jar/файлы) | Старая миграция без кавычек. Сейчас (Q28) в файле `"cast"` — пересобрать jar / обновить репо. |
| `pg_restore: … already exists` | Без `--clean --if-exists` в непустую БД. Либо добавить флаги, либо пустая БД. |
| `load`: `ОШИБКА: … batch` | Посмотреть строку выше — в ней SQLState; чаще всего = нет таблицы (см. выше) или битая строка JSONL (сначала `validate`). |

---

## 5. Быстрый чек-лист с нуля

```bat
cd D:\study\ArtistWayService
docker compose up -d
C:\tools\jdk-21\bin\java -jar etl\target\etl.jar checkdb
C:\tools\jdk-21\bin\java -jar etl\target\etl.jar validate data\crawl\dev_subset.jsonl
C:\tools\jdk-21\bin\java -jar etl\target\etl.jar load --migrate server\migrations\0001_init.sql data\crawl\dev_subset.jsonl
```

Дальше (по готовности файла/БД) — B2c-приёмка и B3.
