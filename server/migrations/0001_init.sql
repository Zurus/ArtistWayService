-- 0001_init.sql — схема КиноНить v1.3 (docs/backend_spec.md §4, Q17)
-- Применение: psql (по tools/.env) -v ON_ERROR_STOP=1 -f server/migrations/0001_init.sql
--   (файл идемпотентен: CREATE ... IF NOT EXISTS; повторный прогон безопасен)
--
-- Решение (зафиксировано в файле и в debugging.md, Q22):
--   ВНЕШНИХ ОГРАНИЧЕНИЙ (FOREIGN KEY) НЕТ намеренно:
--   1) bulk-загрузка 30–50 млн рёбер — FK-проверки удваивают стоимость
--      upsert'ов и требуют порядка «сначала ссылки, потом рёбра» в лоадере;
--   2) ссылочная целостность гарантируется ValidateCrawl (B2b: инвариант
--      «cast/crew → существующие persons/titles») + LoadCrawl (порядок
--      pass'ов: persons/titles → cast/crew → связи).
--   3) FK-индексы на 30–50 млн строк — лишние гигабайты на NVMe 100 GB.
--
-- Типы: popularity/vote_average — DOUBLE PRECISION; dates — DATE
--   (лоадер нормализует TMDB-заглушки '0001-01-01' → NULL);
--   tmdb_raw.media_type — NOT NULL DEFAULT '' (пост-NULL в PK у Postgres
--   не гарантирует уникальность; '' — детерминированное «неизвестно»).
-- Двойной диалект (Q25, Q27): тексты написаны так, чтобы применяться как к
-- Postgres (15+), так и к H2 в PostgreSQL-режиме (тесты B2c/B4):
--   TEXT ARRAY (вместо TEXT[]), TIMESTAMP WITH TIME ZONE (вместо TIMESTAMPTZ);
--   CAST/KEY/VALUE — зарезервированные слова в Postgres и H2 одновременно:
--   кавычки ("cast", "key", "value") обязательны и работают в обоих
--   диалектах одинаково (Q28).

-- ============================================================ persons ====
CREATE TABLE IF NOT EXISTS persons (
    person_id            INTEGER      NOT NULL,
    name                 TEXT         NOT NULL,
    original_name        TEXT,
    also_known_as        TEXT ARRAY,
    gender               SMALLINT,
    birthday             DATE,
    deathday             DATE,
    place_of_birth       TEXT,
    imdb_id              TEXT,
    known_for_department TEXT,
    popularity           DOUBLE PRECISION,
    profile_path         TEXT,
    wikidata_id          TEXT,
    commons_url          TEXT,
    local_path           TEXT,
    portrait_license     TEXT,
    portrait_attribution TEXT,
    CONSTRAINT persons_pkey PRIMARY KEY (person_id)
);

-- ============================================================ titles =====
-- ID-пространства TMDB movie/tv пересекаются → PK включает media_type.
CREATE TABLE IF NOT EXISTS titles (
    id                 INTEGER NOT NULL,
    media_type         TEXT    NOT NULL CHECK (media_type IN ('movie', 'tv')),
    title              TEXT    NOT NULL,
    original_title     TEXT,
    original_language  TEXT,
    release_date       DATE,
    first_air_date     DATE,
    status             TEXT,
    runtime            INTEGER,
    poster_path        TEXT,
    backdrop_path      TEXT,
    vote_average       DOUBLE PRECISION,
    vote_count         INTEGER,
    popularity         DOUBLE PRECISION,
    overview           TEXT,
    number_of_seasons  INTEGER,
    CONSTRAINT titles_pkey PRIMARY KEY (id, media_type)
);

-- ====================================================== cast (рёбра) =====
-- credit_id — UUID TMDB (стабильный, переиспользуется между запросами).
-- "order" — позиция в титрах (ключевое слово SQL → кавычки).
CREATE TABLE IF NOT EXISTS "cast" (
    credit_id  TEXT    NOT NULL,
    person_id  INTEGER NOT NULL,
    title_id   INTEGER NOT NULL,
    media_type TEXT    NOT NULL,
    character  TEXT,
    "order"    INTEGER,
    CONSTRAINT cast_pkey PRIMARY KEY (credit_id)
);
CREATE INDEX IF NOT EXISTS cast_person_idx        ON "cast" (person_id);
CREATE INDEX IF NOT EXISTS cast_title_idx         ON "cast" (title_id, media_type);

-- ====================================================== crew (максимум) ==
-- В граф пар не входит (Q-решение: пары только по cast); «по максимуму».
CREATE TABLE IF NOT EXISTS crew (
    credit_id  TEXT    NOT NULL,
    person_id  INTEGER NOT NULL,
    title_id   INTEGER NOT NULL,
    media_type TEXT    NOT NULL,
    job        TEXT,
    department TEXT,
    CONSTRAINT crew_pkey PRIMARY KEY (credit_id)
);
CREATE INDEX IF NOT EXISTS crew_person_idx ON crew (person_id);
CREATE INDEX IF NOT EXISTS crew_title_idx  ON crew (title_id, media_type);

-- ============================================================= genres ====
-- movie/tv — разные ID-пространства TMDB → PK(id, media_type).
CREATE TABLE IF NOT EXISTS genres (
    id         INTEGER NOT NULL,
    media_type TEXT    NOT NULL,
    name       TEXT    NOT NULL,
    CONSTRAINT genres_pkey PRIMARY KEY (id, media_type)
);

-- ======================================================= title_genres ====
CREATE TABLE IF NOT EXISTS title_genres (
    title_id   INTEGER NOT NULL,
    media_type TEXT    NOT NULL,
    genre_id   INTEGER NOT NULL,
    CONSTRAINT title_genres_pkey
        PRIMARY KEY (title_id, media_type, genre_id)
);

-- ==================================================== title_countries ====
-- production_countries (фильмы) / origin_country (сериалы).
CREATE TABLE IF NOT EXISTS title_countries (
    title_id     INTEGER NOT NULL,
    media_type   TEXT    NOT NULL,
    iso_code     TEXT    NOT NULL,
    country_name TEXT,
    CONSTRAINT title_countries_pkey
        PRIMARY KEY (title_id, media_type, iso_code)
);

-- ========================================================== tmdb_raw =====
-- Сырой JSON КАЖДОГО ответа TMDB (B8): любой будущий критерий —
-- SELECT из payload без ре-краула.
CREATE TABLE IF NOT EXISTS tmdb_raw (
    endpoint   TEXT    NOT NULL,
    tmdb_id    INTEGER NOT NULL,
    media_type TEXT    NOT NULL DEFAULT '',
    payload    JSONB   NOT NULL,
    fetched_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT tmdb_raw_pkey PRIMARY KEY (endpoint, tmdb_id, media_type)
);

-- ======================================================== sync_meta ======
-- Контрольные точки инкремента (страница / max id / change keys).
CREATE TABLE IF NOT EXISTS sync_meta (
    "key"        TEXT NOT NULL,
    "value"      TEXT,
    updated_at   TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT sync_meta_pkey PRIMARY KEY ("key")
);

-- ====================================================== pairs_cache ======
-- Фаза 3b (опционально): материализованные пары популярного пула.
CREATE TABLE IF NOT EXISTS pairs_cache (
    a       INTEGER NOT NULL,
    b       INTEGER NOT NULL,
    d       INTEGER NOT NULL,
    path    JSONB,
    quality DOUBLE PRECISION,
    CONSTRAINT pairs_cache_abd UNIQUE (a, b, d)
);

-- ===================================================== collections =======
-- Франшизы TMDB — ВСЕ (B4c, Q17); тривиальные отфильтровываются
-- запросом (часть ≥ 3), не краулом.
CREATE TABLE IF NOT EXISTS collections (
    tmdb_id      INTEGER NOT NULL,
    name         TEXT    NOT NULL,
    description  TEXT,
    poster_path  TEXT,
    media_type   TEXT    NOT NULL CHECK (media_type IN ('movie', 'tv')),
    part_count   INTEGER,
    CONSTRAINT collections_pkey PRIMARY KEY (tmdb_id)
);

CREATE TABLE IF NOT EXISTS collection_titles (
    tmdb_collection_id INTEGER NOT NULL,
    title_id           INTEGER NOT NULL,
    media_type         TEXT    NOT NULL,
    position           INTEGER,
    CONSTRAINT collection_titles_pkey
        PRIMARY KEY (tmdb_collection_id, title_id, media_type)
);

-- ================================================== curated_lists ========
-- Шорт-лист tools/curated_lists.txt (B4c, Q17); «все списки» в API нет.
CREATE TABLE IF NOT EXISTS curated_lists (
    tmdb_id     INTEGER NOT NULL,
    name        TEXT    NOT NULL,
    description TEXT,
    list_type   TEXT    NOT NULL CHECK (list_type IN ('list', 'official')),
    created_by  TEXT,
    CONSTRAINT curated_lists_pkey PRIMARY KEY (tmdb_id)
);

CREATE TABLE IF NOT EXISTS list_titles (
    tmdb_list_id INTEGER NOT NULL,
    title_id     INTEGER NOT NULL,
    media_type   TEXT    NOT NULL,
    position     INTEGER,
    CONSTRAINT list_titles_pkey
        PRIMARY KEY (tmdb_list_id, title_id, media_type)
);
