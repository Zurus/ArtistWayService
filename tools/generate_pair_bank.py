#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Генератор банка пар «КиноНить» (D4, docs/debugging.md).

Банк = предвычисленные пары с известной глубиной для пула 117 актёров
(GamePairRepositoryImpl.PAIR_ACTORS). Д7: старт игры с глубиной 2 без
сети — 0 запросов к TMDB.

Один файл, только stdlib Python 3 (pip-пакетов нет).
Запускать на машине с доступом к api.themoviedb.org (VPN):

    python tools/generate_pair_bank.py --selftest     # офлайн: самопроверка логики (без VPN и ключа)
    python tools/generate_pair_bank.py --limit 10     # смоук: первые 10 актёров
    python tools/generate_pair_bank.py                # полный: пары d=2 (по умолчанию)
    python tools/generate_pair_bank.py --depth3 --yes # + d=3 (долго; оценка печатиется перед стартом)

Ключ TMDB: env TMDB_API_KEY, либо --key KEY, либо константа TMDB_API_KEY
ниже, иначе — интерактивный ввод. Ключ ни в выходной файл, ни в кэш не
попадает (ключ кэша — sha1 пути без ключа).

Метод, фаза 1 (d=2):
  1. Фильмографии актёров: /person/{id}/movie_credits — только cast,
     без пагинации (точно как приложение: ActorRepositoryImpl).
     D20: из films исключаются элементы cast с release_date > сегодня
     (невышедшие фильмы не попадают в банк; release_date None/пусто —
     остаётся). Точка фильтра — extract_person_credits(data, today),
     чистая функция (selftest на моках).
  2. Составы фильмов: /movie/{id}/credits — только cast (crew игнорируем,
     MovieRepositoryImpl).
  3. Множества ко-актёров. Для каждой упорядоченной пары (A, B) без
     общего фильма (d=1 — тривиальная, приложение её отбраковывает) с
     общим ко-актёром X — путь [fA, X, fB]. По одному пути на пару
     (минимальные ID) — детерминированность. fA != fB автоматически:
     равенство означало бы общий фильм (d=1).

Фаза 2 (--depth3): для пар без d=2 — путь [f1, X, f2, Y, f3]:
X — ко-актёр A с пулевой сосуществованностью >= --d3-min-overlap (по
умолчанию 2), Y — ко-актёр B, f2 — фильм с X и Y. Медленнее: для X —
его фильмография + составы его фильмов (оценка ~100–500k запросов,
несколько часов при 50/10s). Перед стартом — оценка и подтверждение
(--yes). Банк сохраняется после фазы 1; фаза 2 — инкрементально
(Ctrl-C безопасен).

Выход (контракт D7): debugging/pairs_bank_v1.json
    {"version": 1, "pool": [117 ID], "names": {"ID": имя},
     "pairs": [{"s": A, "t": B, "d": 2, "p": [fA, X, fB]},
               {"s": A, "t": B, "d": 3, "p": [f1, X, f2, Y, f3]}]}
Только ID и имена, без ключей. names — строковые ключи (ограничение
JSON-объекта).

Кэш: tools/.pair_bank_cache/ (gitignored) — сырые JSON-ответы;
повторные прогоны почти бесплатны. Rate-limit: 50 запросов / 10 c.

D10 (docs/debugging.md): отдельные ошибки TMDB НЕ прерывают прогон —
проблемный актёр/фильм пропускается, ошибка пишется в лог (по умолчанию
debugging/pair_bank_errors.log; ключа в логе нет), в конце — сводка
пропущенных ID (тоже в лог). 404 — информация (stdout), не ошибка.
Прерывают прогон: 401 (неверный ключ) либо 25 подряд ошибок (массовый
сбой — проверь VPN). --error-log PATH — путь к логу ошибок.
"""

import getpass
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import deque
from datetime import date

# ============================ настройки ============================

# Ключ можно вписать сюда, либо через env TMDB_API_KEY / --key,
# иначе скрипт спросит при запуске.
TMDB_API_KEY = ""

API = "https://api.themoviedb.org/3"
LANGUAGE = "en-US"

CACHE_DIR = "tools/.pair_bank_cache"
OUT_DEFAULT = "debugging/pairs_bank_v1.json"
ERROR_LOG_DEFAULT = "debugging/pair_bank_errors.log"   # D10

RATE_LIMIT = 50        # максимум запросов за RATE_WINDOW_S
RATE_WINDOW_S = 10.0

MASS_FAILURES = 25     # D10: столько ошибок подряд → массовый сбой → стоп

D3_MIN_OVERLAP = 2     # фаза 2: мин. число фильмов пула, в которых есть X

# Пул 117 (D2) — ТОЧНО GamePairRepositoryImpl.PAIR_ACTORS:
# 107 из tools/generate_start_pool.py (start_pool_130, 97 популярных
# фильмов, пересечение кастов >= 2) + 10 legacy-звёзд.
# При регенерации пула — обновить список и перезапустить скрипт.
POOL = [
    16851, 3223, 16828, 505710, 1136406, 103, 1813, 2283, 9281, 27972,
    55636, 57755, 72129, 74568, 237455, 530025, 1190668, 1211946, 1373737, 1233,
    1245, 1640, 2954, 3810, 3895, 6162, 8691, 9048, 15277, 20089,
    22970, 44079, 55936, 71580, 83002, 89599, 91606, 96066, 117642, 225730,
    543530, 932967, 933238, 1880755, 19, 192, 515, 887, 1229, 1231,
    1892, 1896, 2037, 2231, 2963, 3141, 3894, 8210, 10401, 10980,
    10989, 11288, 12052, 13014, 17052, 17604, 20766, 22226, 27578, 30082,
    38673, 43667, 45405, 55585, 56446, 58502, 71070, 77069, 79006, 83854,
    100766, 110298, 111640, 111691, 121716, 167564, 172069, 205923, 220914, 457386,
    513677, 543261, 561869, 986808, 1091324, 1161474, 1477958, 1516266, 1542283, 1649152,
    1731537, 2028037, 2430993, 2569691, 2593824, 4019851, 4389435,
    # legacy-звёзды (MVP), не входят в сгенерированный пул:
    31, 38, 39, 42, 122, 287, 385, 5381, 9226, 2518,
]


# ============================ лимит и счётчики ============================

class RateLimiter:
    """Скользящее окно: не более RATE_LIMIT запросов за RATE_WINDOW_S."""

    def __init__(self):
        self._times = deque()

    def wait(self) -> None:
        now = time.monotonic()
        if len(self._times) >= RATE_LIMIT:
            sleep_for = RATE_WINDOW_S - (now - self._times[0])
            if sleep_for > 0:
                time.sleep(sleep_for)
                now = time.monotonic()
        self._times.append(now)


class Stats:
    def __init__(self):
        self.network = 0
        self.cache_hits = 0
        self.start = time.monotonic()

    def elapsed_min(self) -> float:
        return (time.monotonic() - self.start) / 60.0


# ============================ D10: обработка отдельных ошибок ============================

class ErrorLog:
    """D10: отдельный лог ошибок всего прогона (append, без ключей).

    Строка: время | вид сущности ID | path?params (без ключа) | ошибка.
    API-ключ в лог не попадает: пишутся только path и params запроса
    (ключ добавляется внутри get_json); страховка — маскировка
    `api_key=...` в тексте ошибки. 404 — не ошибка: заметка в stdout
    (инфо), сюда не пишется.
    """

    def __init__(self, path):
        self.path = path
        self.actors = []    # (id, reason) — пропущенные актёры (ошибка)
        self.movies = []    # (id, reason) — пропущенные фильмы (ошибка)
        self.other = []     # (kind, id, reason) — прочие (d=3, …)
        self.notfound_actors = []   # 404: нет фильмографии (инфо)
        self.notfound_movies = []   # 404: пустой состав (инфо)
        d = os.path.dirname(path)
        if d:
            os.makedirs(d, exist_ok=True)
        with open(self.path, "a", encoding="utf-8") as f:
            f.write(f"===== run {time.strftime('%Y-%m-%d %H:%M:%S')} =====\n")

    @staticmethod
    def _clean(text):
        """Страховочная маскировка ключа в тексте ошибки."""
        return re.sub(r"api_key=[^&\s\"']+", "api_key=***", text)

    def reason(self, exc) -> str:
        if isinstance(exc, urllib.error.HTTPError):
            base = f"HTTP {exc.code} {exc.reason}"
        else:
            base = f"{type(exc).__name__}: {str(exc)[:200]}"
        return self._clean(base)

    def record(self, kind, entity_id, path, params, exc) -> str:
        """Залогировать ошибку; вернуть краткую причину (для print/сводки)."""
        reason = self.reason(exc)
        q = urllib.parse.urlencode(params)
        stamp = time.strftime("%Y-%m-%d %H:%M:%S")
        line = (f"{stamp} | {kind} {entity_id} | "
                f"{path if not q else path + '?' + q} | {reason}")
        with open(self.path, "a", encoding="utf-8") as f:
            f.write(line + "\n")
        if kind == "actor":
            self.actors.append((entity_id, reason))
        elif kind == "movie":
            self.movies.append((entity_id, reason))
        else:
            self.other.append((kind, entity_id, reason))
        return reason

    def note_notfound(self, kind, entity_id):
        """404 — инфо, не ошибка (D10)."""
        if kind == "actor":
            self.notfound_actors.append(entity_id)
        else:
            self.notfound_movies.append(entity_id)

    def summary(self) -> str:
        lines = ["--- СВОДКА ПРОГОНА (D10) ---",
                 f"Ошибки, пропущено актёров: {len(self.actors)}"]
        lines += [f"  актёр {a}: {r}" for a, r in self.actors]
        lines.append(f"Ошибки, пропущено фильмов (пустой состав): "
                     f"{len(self.movies)}")
        lines += [f"  фильм {m}: {r}" for m, r in self.movies]
        if self.other:
            lines.append(f"Прочие ошибки: {len(self.other)}")
            lines += [f"  {k} {i}: {r}" for k, i, r in self.other]
        na = self.notfound_actors
        nm = self.notfound_movies
        lines.append(f"404, нет фильмографии (актёры): {len(na)}"
                     + (f" — {', '.join(map(str, na))}" if na else ""))
        lines.append(f"404, пустой состав (фильмы): {len(nm)}"
                     + (f" — {', '.join(map(str, nm))}" if nm else ""))
        lines.append(f"Лог ошибок: {self.path}")
        return "\n".join(lines)

    def write_summary(self):
        with open(self.path, "a", encoding="utf-8") as f:
            f.write(self.summary() + "\n")


def abort_on_mass_failures(consec, errlog):
    """D10: ошибок подряд >= MASS_FAILURES — массовый сбой (VPN?), стоп."""
    sys.exit(f"МАССОВЫЙ СБОЙ: {consec} ошибок подряд — проверь VPN и доступ"
             f" к api.themoviedb.org. Лог ошибок: {errlog.path}")


# ============================ TMDB ============================

def cache_file_for(path: str, params: dict) -> str:
    """Путь кэша: sha1 от 'path?params' БЕЗ ключа."""
    q = urllib.parse.urlencode(params)
    digest = hashlib.sha1(f"{path}?{q}".encode("utf-8")).hexdigest()
    return os.path.join(CACHE_DIR, digest + ".json")


def get_json(key, path, params, limiter, stats):
    """GET с кэшем, rate-limit и ретраями. 404 → None (кашируется)."""
    fp = cache_file_for(path, params)
    if os.path.exists(fp):
        with open(fp, encoding="utf-8") as f:
            raw = f.read()
        stats.cache_hits += 1
        return None if raw == "" else json.loads(raw)

    full_params = dict(params)
    full_params["api_key"] = key
    url = f"{API}/{path}?{urllib.parse.urlencode(full_params)}"
    for attempt in range(4):
        limiter.wait()
        try:
            with urllib.request.urlopen(url, timeout=30) as r:
                data = json.loads(r.read().decode("utf-8"))
            stats.network += 1
            os.makedirs(CACHE_DIR, exist_ok=True)
            with open(fp, "w", encoding="utf-8") as f:
                json.dump(data, f)
            return data
        except urllib.error.HTTPError as e:
            stats.network += 1
            if e.code == 401:
                sys.exit("TMDB-ключ отклонён (401). Проверь TMDB_API_KEY.")
            if e.code == 404:
                os.makedirs(CACHE_DIR, exist_ok=True)
                with open(fp, "w", encoding="utf-8"):
                    pass  # пустой файл = маркер «не существует»
                return None
            if e.code == 429:
                try:
                    wait = int(float(e.headers.get("Retry-After", "10")))
                except ValueError:
                    wait = 10
                print(f"  429 rate-limit на {path} — ждём {wait} c")
                time.sleep(wait)
                continue
            if 500 <= e.code < 600:
                time.sleep(2 * (attempt + 1))
                continue
            raise
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError):
            time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"Не удалось получить {path} после 4 попыток (VPN?)")


def is_released(release_date, today):
    """D20: фильм уже вышел (не в будущем) на дату [today] (datetime.date)?
    release_date в cast[] movie_credits — строка "ГГГГ-ММ-ДД" (редко
    только "ГГГГ") или None/пусто. Неизвестная/нераспарсенная дата —
    True (оставляем: неизвестность ≠ невышедший, как в приложении —
    ReleaseDateFilter). Дата > today → False; только год — False лишь
    при годе > текущем (текущий год — неизвестно, вышел ли).
    → bool."""
    rd = release_date.strip() if isinstance(release_date, str) else ""
    if not rd:
        return True
    parts = rd.split("-")
    try:
        if len(parts) == 1 and len(rd) == 4:
            return int(rd) <= today.year
        if len(parts) == 3:
            y, m, d = (int(p) for p in parts)
            return date(y, m, d) <= today
    except (ValueError, TypeError):
        pass
    return True


def extract_person_credits(data, today=None):
    """D19/D20: разбор ответа person/{id}/movie_credits (чистая функция —
    selftest на МОКЕ реальной формы).
    Форма ответа: сверху — id, name, cast[], crew[]; profile_path
    СВЕРХУ НЕТ (TMDB) — только внутри элементов cast[] (и в отдельном
    ответе person/{id}).
    D20: если задан today (datetime.date) — из films исключаются
    элементы cast с release_date > today (невышедшие фильмы: не в банке
    и не на телефоне — в приложении тот же фильтр, ReleaseDateFilter);
    release_date None/неизвестно — остаются. today=None — без фильтра
    (сост. совместимость).
    → {"name", "films", "profile_path"}; profile_path — первый
    непустой в cast[] (crew не в счёт) — независимо от даты выхода
    (фото актёра, не фильма)."""
    cast = data.get("cast") or []
    films = set()
    for c in cast:
        mid = c.get("id")
        if mid is None:
            continue
        if today is not None and not is_released(c.get("release_date"), today):
            continue
        films.add(mid)
    profile_path = None
    for c in cast:
        pp = c.get("profile_path")
        if pp:
            profile_path = pp
            break
    return {"name": data.get("name"), "films": sorted(films),
            "profile_path": profile_path}


def fetch_person_credits(key, pid, limiter, stats, today=None):
    """Фильмография актёра (cast, без пагинации) — как в приложении.
    → {"name": str|None, "films": [movie_id...], "profile_path": str|None}
    или None при 404. D13: profile_path — для раздела photos банка;
    D19: из cast[] (в верхнем уровне movie_credits его нет —
    0 доп. запросов). D20: today — фильтр невышедших (см.
    extract_person_credits)."""
    data = get_json(key, f"person/{pid}/movie_credits",
                    {"language": LANGUAGE}, limiter, stats)
    if data is None:
        return None
    return extract_person_credits(data, today)


def fetch_person(key, pid, limiter, stats):
    """D13/D19: полный ответ `person/{id}` (name, profile_path, ...).
    Фолбэк movie_credits: name нет (D13), либо cast пуст (D19: из
    cast[] profile_path взять не из чего) — один запрос на оба поля.
    → dict или None при 404. Ошибки сети пробрасывает вызывающему
    (логирование — там же, как в D10)."""
    return get_json(key, f"person/{pid}", {"language": LANGUAGE},
                    limiter, stats)


def fetch_movie_cast(key, mid, limiter, stats):
    """Состав фильма (cast; crew игнорируем) — как в приложении.
    → [person_id...] или None при 404 (D10: 404 — инфо, не ошибка)."""
    data = get_json(key, f"movie/{mid}/credits",
                    {"language": LANGUAGE}, limiter, stats)
    if data is None:
        return None
    return [c["id"] for c in (data.get("cast") or []) if c.get("id") is not None]


# ============================ логика (чистые функции) ============================

def build_coactors(pool, filmographies, casts):
    """coactors[a] = {x: [фильмы a с x, по возрастанию]}.
    Собирается из cast фильмов a (сам актёр тоже входит в cast своих
    фильмов — концы пути отбрасываем при выборе)."""
    coactors = {}
    for a in pool:
        by_x = {}
        for f in filmographies.get(a, []):
            for x in casts.get(f, []):
                by_x.setdefault(x, set()).add(f)
        coactors[a] = {x: sorted(fs) for x, fs in by_x.items()}
    return coactors


def find_d2_pairs(pool, filmographies, coactors):
    """Упорядоченные пары (a, b), a ≠ b, с путём d=2 [fA, X, fB].
    Пары с общим фильмом (d=1) НЕ возвращаются — учтены в d1_count.
    Детерминированно: X = мин. ID, fA/fB = мин. ID фильмов.
    → (pairs: [dict], d1_count: int)"""
    pairs = []
    d1_count = 0
    films_of = {a: set(filmographies.get(a, [])) for a in pool}
    cokeys = {a: set(coactors[a]) for a in pool}
    for a in pool:
        fa_set = films_of[a]
        ca = coactors[a]
        ka = cokeys[a]
        for b in pool:
            if a == b:
                continue
            if fa_set & films_of[b]:
                d1_count += 1
                continue
            common = ka & cokeys[b]
            common.discard(a)
            common.discard(b)
            if not common:
                continue
            x = min(common)
            pairs.append({"s": a, "t": b, "d": 2,
                          "p": [ca[x][0], x, coactors[b][x][0]]})
    return pairs, d1_count


def find_d3_path(a, b, coactors, get_films, get_cast, cooccurrence, min_overlap):
    """Путь d=3 для пары без d=2: [f1, X, f2, Y, f3].
    X — ко-актёр a с сосуществованностью >= min_overlap (сначала больше,
    затем по ID); Y — ко-актёр b в фильме f2, где есть X.
    get_films(x)/get_cast(f) — ленивые доступы (с кэшем).
    → [f1, X, f2, Y, f3] или None. Детерминированно."""
    ca, cb = coactors[a], coactors[b]
    cands = [x for x in ca
             if x not in (a, b) and cooccurrence.get(x, 0) >= min_overlap]
    cands.sort(key=lambda x: (-cooccurrence.get(x, 0), x))
    for x in cands:
        for f2 in get_films(x):
            for y in sorted(get_cast(f2)):
                if y in (a, b) or y not in cb:
                    continue
                return [ca[x][0], x, f2, y, cb[y][0]]
    return None


def d3_pending(pool, filmographies, pairs_d2):
    """Упорядоченные пары без общего фильма и без d=2 — кандидаты в d=3."""
    have2 = {(p["s"], p["t"]) for p in pairs_d2}
    films_of = {a: set(filmographies.get(a, [])) for a in pool}
    out = []
    for a in pool:
        for b in pool:
            if a == b or (a, b) in have2 or films_of[a] & films_of[b]:
                continue
            out.append((a, b))
    return out


def build_bank(pool, names, pairs, photos=None):
    """JSON банка (контракт D7, D13): только ID, имена, опц. фото, без ключей."""
    bank = {
        "version": 1,
        "pool": list(pool),
        "names": {str(a): (names.get(a) or f"Actor {a}") for a in pool},
        "pairs": pairs,
    }
    # D13: опциональный раздел photos (profile_path пула из movie_credits);
    # без записей — раздел не пишем (старые банки и так валидны).
    if photos:
        bank["photos"] = {str(a): p for a, p in sorted(photos.items())
                          if a in pool and p}
    return bank


def save_bank(path, bank) -> None:
    d = os.path.dirname(path)
    if d:
        os.makedirs(d, exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(bank, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, path)


# ============================ самопроверка (офлайн) ============================

def selftest() -> None:
    """Офлайн-проверка логики без сети и ключа."""
    global get_json  # D19: мок get_json для проверки fetch_person_credits
    pool = [1, 2, 3, 4]
    casts = {
        100: [1, 9],
        101: [9, 2],
        102: [1, 2],    # общий 1 и 2 → d=1
        103: [3, 9],
        104: [2, 7],
        105: [7, 3],
        200: [1, 5],
        201: [5, 4],
        202: [4, 6],
        300: [6, 3],
    }
    filmographies = {
        1: [100, 102, 200],
        2: [101, 102, 104],
        3: [103, 105, 300],
        4: [201, 202],
    }
    films_by_person = {}
    for f, cs in casts.items():
        for x in cs:
            films_by_person.setdefault(x, set()).add(f)
    films_by_person = {x: sorted(fs) for x, fs in films_by_person.items()}
    cooccurrence = {x: len(fs) for x, fs in films_by_person.items()}

    checks = 0

    def ok(cond, msg):
        nonlocal checks
        if not cond:
            raise AssertionError(msg)
        checks += 1

    # Пул: ровно 117, без дублей (D2)
    ok(len(POOL) == 117, f"пул: ждём 117 актёров, получено {len(POOL)}")
    ok(len(set(POOL)) == 117, "пул: дубли ID")

    coactors = build_coactors(pool, filmographies, casts)
    pairs, d1_count = find_d2_pairs(pool, filmographies, coactors)

    expected_d2 = {
        (1, 3): [100, 9, 103],
        (3, 1): [103, 9, 100],
        (1, 4): [200, 5, 201],
        (4, 1): [201, 5, 200],
        (2, 3): [104, 7, 105],
        (3, 2): [105, 7, 104],
        (3, 4): [300, 6, 202],
        (4, 3): [202, 6, 300],
    }
    got_d2 = {(p["s"], p["t"]): p["p"] for p in pairs}
    ok(got_d2 == expected_d2, f"d2: ждали {expected_d2}, получено {got_d2}")
    ok(d1_count == 2, f"d1: ждём 2, получено {d1_count}")
    ok((1, 2) not in got_d2 and (2, 1) not in got_d2,
       "d1-пара (общий фильм) попала в банк")

    # Любой d2-путь проходимо: a∈cast(fA), x∈cast(fA), x∈cast(fB), b∈cast(fB)
    for (a, b), (fa, x, fb) in got_d2.items():
        ok(a in casts[fa] and x in casts[fa]
           and x in casts[fb] and b in casts[fb],
           f"d2-путь ({a},{b}) непроходимо: {(fa, x, fb)}")
        ok(fa != fb, f"d2-путь ({a},{b}): fA == fB")
        ok(x not in (a, b), f"d2-путь ({a},{b}): X — конец пары")

    # d3
    pending = d3_pending(pool, filmographies, pairs)
    ok(sorted(pending) == [(2, 4), (4, 2)], f"pending d3: {pending}")

    def get_films(x):
        return films_by_person.get(x, [])

    def get_cast(f):
        return casts.get(f, [])

    ok(find_d3_path(2, 4, coactors, get_films, get_cast, cooccurrence, 1)
       == [102, 1, 200, 5, 201], "d3 (2,4)")
    ok(find_d3_path(4, 2, coactors, get_films, get_cast, cooccurrence, 1)
       == [201, 5, 200, 1, 102], "d3 (4,2)")

    for (a, b), path in {
        (2, 4): [102, 1, 200, 5, 201],
        (4, 2): [201, 5, 200, 1, 102],
    }.items():
        f1, x, f2, y, f3 = path
        ok(len({f1, f2, f3}) == 3, f"d3 ({a},{b}): фильмы не различны")
        ok(a in casts[f1] and x in casts[f1] and x in casts[f2]
           and y in casts[f2] and y in casts[f3] and b in casts[f3],
           f"d3 ({a},{b}): непроходимо")
        ok(x not in (a, b) and y not in (a, b),
           f"d3 ({a},{b}): середина совпадает с концом")

    # Детерминированность
    ok(find_d3_path(2, 4, coactors, get_films, get_cast, cooccurrence, 1)
       == find_d3_path(2, 4, coactors, get_films, get_cast, cooccurrence, 1),
       "d3: недетерминированно")
    ok(find_d2_pairs(pool, filmographies, coactors)[0] == pairs,
       "d2: недетерминированно")

    # Филтр сосуществованности: у (4,2) нет X с cooccurrence >= 3
    ok(find_d3_path(4, 2, coactors, get_films, get_cast, cooccurrence, 3) is None,
       "d3: фильтр min_overlap не сработал")
    ok(find_d3_path(2, 4, coactors, get_films, get_cast, cooccurrence, 3)
       == [102, 1, 200, 5, 201], "d3 (2,4) при min_overlap=3")

    # Схема JSON банка (контракт D7; D13: +опциональный photos)
    names = {1: "One", 2: "Two", 3: "Three", 4: "Four"}
    bank = build_bank(pool, names,
                      pairs + [{"s": 2, "t": 4, "d": 3, "p": [102, 1, 200, 5, 201]}])
    ok(set(bank) <= {"version", "pool", "names", "pairs", "photos"}
       and {"version", "pool", "names", "pairs"} <= set(bank),
       f"ключи банка: {set(bank)}")
    ok("photos" not in bank, "банк без photos: раздел не пишется")
    ok(bank["version"] == 1 and bank["pool"] == pool, "банк: version/pool")
    ok(set(bank["names"]) == {str(a) for a in pool}, "банк: ключи names")
    for p in bank["pairs"]:
        ok(set(p) == {"s", "t", "d", "p"}, f"ключи пары: {set(p)}")
        ok(len(p["p"]) == (3 if p["d"] == 2 else 5), f"длина p: {p}")
        ok(all(isinstance(v, int) for v in p["p"]), "p: не все int")

    # D13: photos — опциональный раздел (ключи str, пустые/вне-пула — мимо)
    photos = {1: "/one.jpg", 2: "/two.jpg", 3: "", 9: "/not-in-pool.jpg"}
    bank_p = build_bank(pool, names, pairs, photos)
    ok(bank_p.get("photos") == {"1": "/one.jpg", "2": "/two.jpg"},
       f"photos: пустые/вне-пула отброшены: {bank_p.get('photos')}")
    ok(set(bank_p) == {"version", "pool", "names", "pairs", "photos"},
       "банк с photos: полный набор ключей")

    # D19: разбор movie_credits на МОКЕ реальной формы ответа: сверху —
    # id/name/cast/crew, profile_path СВЕРХУ НЕТ (регрессия: старый код
    # читал верхний data["profile_path"] → всегда None → 0 фото в банке).
    mc = {
        "id": 2879,
        "name": "Test Actor",
        "cast": [
            {"id": 100, "name": "Film A", "profile_path": None},
            {"id": 101, "name": "Film B", "profile_path": "/test123.jpg"},
            {"id": 100, "name": "Film A", "profile_path": "/test123.jpg"},
        ],
        "crew": [
            {"id": 100, "name": "Film A", "job": "Actor",
             "profile_path": "/not-from-crew.jpg"},
        ],
    }
    ok("profile_path" not in mc,
       "D19 мок: сверху нет profile_path (форма ответа TMDB)")
    ec = extract_person_credits(mc)
    ok(ec["name"] == "Test Actor", "D19: name — сверху")
    ok(ec["films"] == [100, 101], "D19: films — из cast (дедуп, сортировка)")
    ok(ec["profile_path"] == "/test123.jpg",
       "D19: profile_path — первый непустой в cast[] (crew не в счёт)")
    ok(extract_person_credits({"id": 1, "name": "X",
                               "cast": [], "crew": []})
       ["profile_path"] is None,
       "D19: cast пуст → profile_path None (фолбэк person/{id})")
    ok(extract_person_credits({"id": 1, "name": "X",
                               "cast": [{"id": 5, "profile_path": ""}],
                               "crew": []})["profile_path"] is None,
       "D19: пустой profile_path в cast → None")
    # D19: fetch_person_credits САМО (сеть замocked) — ловит возврат
    # к извлечению из верхнего уровня мимо extract_*
    real_get_json = get_json
    try:
        get_json = lambda *args, **kwargs: mc
        pc = fetch_person_credits(None, 2879, None, None)
        ok(pc is not None and pc["name"] == "Test Actor"
           and pc["films"] == [100, 101]
           and pc["profile_path"] == "/test123.jpg",
           f"D19: fetch_person_credits — profile_path из cast[]: {pc}")
        get_json = lambda *args, **kwargs: None
        ok(fetch_person_credits(None, 2879, None, None) is None,
           "D19: fetch_person_credits — 404 (get_json → None) → None")
    finally:
        get_json = real_get_json

    # D20: фильтр невышедших (release_date > сегодня) — чистая логика
    # на фиксированной today (детерминизм: не от реальных часов).
    t20 = date(2026, 12, 5)
    ok(is_released(None, t20) is True, "D20: release_date None → оставить")
    ok(is_released("", t20) is True, "D20: пустая release_date → оставить")
    ok(is_released("garbage", t20) is True, "D20: нераспарсенная → оставить")
    ok(is_released("2026-12-05", t20) is True, "D20: дата == сегодня → оставить")
    ok(is_released("2026-12-06", t20) is False, "D20: дата > сегодня → исключить")
    ok(is_released("2020-05-10", t20) is True, "D20: дата < сегодня → оставить")
    ok(is_released("2099", t20) is False, "D20: только год, в будущем → исключить")
    ok(is_released("2026", t20) is True, "D20: только год, текущий → оставить")
    mc20 = {
        "id": 2879, "name": "Test Actor",
        "cast": [
            {"id": 300, "release_date": "2026-12-06"},   # невышедший
            {"id": 301, "release_date": "2026-12-05"},   # вышел сегодня
            {"id": 302, "release_date": None},           # неизвестно
            {"id": 303, "release_date": "2099"},         # только год
        ],
        "crew": [],
    }
    ec20 = extract_person_credits(mc20, t20)
    ok(ec20["films"] == [301, 302],
       f"D20: films без невышедших: {ec20['films']}")
    ok(extract_person_credits(mc20, None)["films"] == [300, 301, 302, 303],
       "D20: today=None — без фильтра (сост. совместимость)")
    ok(extract_person_credits(mc20)["films"] == [300, 301, 302, 303],
       "D20: today по умолчанию — без фильтра")
    # D20: fetch_person_credits с today (сеть замocked)
    real_get_json = get_json
    try:
        get_json = lambda *args, **kwargs: mc20
        pc20 = fetch_person_credits(None, 2879, None, None, t20)
        ok(pc20 is not None and pc20["films"] == [301, 302],
           f"D20: fetch_person_credits фильтрует по today: {pc20}")
    finally:
        get_json = real_get_json

    dump = json.dumps(bank, ensure_ascii=False)
    ok("api_key" not in dump.lower(), "банк: просочился ключ")

    print(f"SELFTEST OK: {checks} проверок "
          f"(d1/d2/d3, схема+photos, разбор D19, фильтр D20, детерминизм, пул=117)")


# ============================ фазы ============================

def load_key(cli_key):
    if cli_key:
        return cli_key.strip()
    env = os.environ.get("TMDB_API_KEY", "").strip()
    if env:
        return env
    if TMDB_API_KEY:
        return TMDB_API_KEY.strip()
    try:
        return getpass.getpass("TMDB API key: ").strip()
    except (EOFError, KeyboardInterrupt):
        sys.exit("\nКлюч не задан — выход.")


def run_phase1(key, pool, limiter, stats, errlog, today):
    """Фильмографии + составы + пары d=2.
    D10: отдельная ошибка — пропуск актёра/фильма + лог (errlog),
    прогон продолжается; 404 — инфо (stdout), не ошибка;
    массовый сбой (MASS_FAILURES подряд) — стоп.
    D13: имя актёра — из movie_credits, нет — фолбэк на person/{id}
    (1 доп. запрос + WARNING). D19: photos — profile_path из cast[]
    того же ответа (сверху его нет); person/{id} — только если cast
    пуст (и/или в том же запросе фолбэка имени).
    D20: today — дата прогона; из films исключаются невышедшие
    (release_date > today), как в приложении.
    → (filmographies, casts, coactors, pairs_d2, d1_count, names,
       cooccurrence, photos)"""
    print(f"1/3 Фильмографии {len(pool)} актёров...")
    filmographies, names, photos = {}, {}, {}
    consec = 0
    for i, a in enumerate(pool, 1):
        try:
            pc = fetch_person_credits(key, a, limiter, stats, today)
        except Exception as e:  # D10: пропускаем, не прерываем прогон
            consec += 1
            r = errlog.record("actor", a, f"person/{a}/movie_credits",
                              {"language": LANGUAGE}, e)
            print(f"  ERROR: актёр {a} — {r} "
                  f"(пропущен: пар с ним не будет)")
            if consec >= MASS_FAILURES:
                abort_on_mass_failures(consec, errlog)
            filmographies[a] = []
            names[a] = f"Actor {a}"
        else:
            consec = 0
            if pc is None:
                errlog.note_notfound("actor", a)
                print(f"  WARNING: актёр {a} — 404, фильмографии нет "
                      f"(пар с ним не будет)")
                filmographies[a] = []
                names[a] = f"Actor {a}"
            else:
                filmographies[a] = pc["films"]
                name = pc["name"]
                profile = pc.get("profile_path")
                # D13: movie_credits без name — фолбэк на person/{id}
                # (1 доп. запрос + WARNING). D19: profile_path — из
                # cast[] (сверх него в movie_credits НЕТ); person/{id}
                # — ещё и при ПУСТОМ cast (в cast[] profile_path не
                # из чего взять); не хватает и имени и фото — один
                # запрос на оба.
                photo_fb = (not profile) and (not pc["films"])
                if (not name) or photo_fb:
                    try:
                        person = fetch_person(key, a, limiter, stats)
                        if person:
                            if not name:
                                name = person.get("name")
                                if name:
                                    print(f"  WARNING: актёр {a} — "
                                          f"в movie_credits нет name, "
                                          f"взят из person/{a}: {name}")
                            if photo_fb and not profile:
                                profile = person.get("profile_path")
                        elif not name:
                            errlog.note_notfound("actor", a)
                            print(f"  WARNING: актёр {a} — person/{a} тоже "
                                  f"404, имя-заглушка")
                        elif photo_fb:
                            print(f"  WARNING: актёр {a} — person/{a} 404, "
                                  f"без фото")
                    except Exception as e:
                        r = errlog.record("actor", a, f"person/{a}",
                                          {"language": LANGUAGE}, e)
                        if not name:
                            print(f"  WARNING: актёр {a} — в movie_credits "
                                  f"нет name, person/{a} — {r} "
                                  f"(имя-заглушка)")
                        elif photo_fb:
                            print(f"  WARNING: актёр {a} — person/{a} — "
                                  f"{r} (без фото)")
                names[a] = name or f"Actor {a}"
                if profile:
                    photos[a] = profile
        if i % 10 == 0 or i == len(pool):
            print(f"  {i}/{len(pool)}")

    all_films = sorted({f for fs in filmographies.values() for f in fs})
    est_min = len(all_films) * RATE_WINDOW_S / RATE_LIMIT / 60
    print(f"2/3 Составы {len(all_films)} фильмов (~{len(all_films)} запросов, "
          f"~{est_min:.0f} мин при 50/10s)...")
    casts = {}
    consec = 0
    for i, f in enumerate(all_films, 1):
        try:
            cf = fetch_movie_cast(key, f, limiter, stats)
        except Exception as e:  # D10: пропускаем, не прерываем прогон
            consec += 1
            r = errlog.record("movie", f, f"movie/{f}/credits",
                              {"language": LANGUAGE}, e)
            print(f"  ERROR: фильм {f} — {r} (считаем пустой состав)")
            if consec >= MASS_FAILURES:
                abort_on_mass_failures(consec, errlog)
            cf = []
        else:
            consec = 0
            if cf is None:
                errlog.note_notfound("movie", f)
                print(f"  WARNING: фильм {f} — 404, пустой состав (инфо)")
        casts[f] = cf if cf is not None else []
        if i % 200 == 0 or i == len(all_films):
            print(f"  {i}/{len(all_films)}")

    coactors = build_coactors(pool, filmographies, casts)
    cooc = {}
    for a in pool:
        for f in filmographies[a]:
            for x in casts.get(f, []):
                cooc.setdefault(x, set()).add(f)
    cooccurrence = {x: len(fs) for x, fs in cooc.items()}

    print("3/3 Подсчёт пар d=2...")
    pairs, d1_count = find_d2_pairs(pool, filmographies, coactors)
    return (filmographies, casts, coactors, pairs, d1_count, names,
            cooccurrence, photos)


def run_phase2(key, pool, filmographies, coactors, cooccurrence, pairs_d2,
               limiter, stats, min_overlap, out_path, names, yes, errlog,
               photos=None, today=None):
    """d=3 для пар без d=2: оценка + подтверждение + инкрементальные
    сохранения. D10: ошибка при поиске d=3 — пара пропускается + лог.
    D20: today — фильтр невышедших при дозапросе фильмографий X."""
    pending = d3_pending(pool, filmographies, pairs_d2)
    if not pending:
        print("Фаза 2: пар без d=2 нет — делать нечего.")
        return []
    cands = {x for a in pool for x in coactors[a]
             if cooccurrence.get(x, 0) >= min_overlap}
    avg_films = max(1, sum(len(f) for f in filmographies.values()) // len(pool))
    est = len(cands) * (1 + avg_films)
    est_min = est * RATE_WINDOW_S / RATE_LIMIT / 60
    print(f"\nФаза 2 (d=3): {len(pending)} упорядоченных пар без d=2, "
          f"{len(cands)} кандидатных мостов X (сосуществование >= {min_overlap}).")
    print(f"Оценка-верх: ~{est} запросов (~{est_min:.0f} мин при 50/10s). "
          f"Кэш и ранние остановки снижают реальную стоимость; "
          f"Ctrl-C безопасен (банк после фазы 1 уже сохранён).")
    if not yes:
        try:
            ans = input("Продолжить? [y/N] ").strip().lower()
        except EOFError:
            ans = ""
        if ans not in ("y", "yes"):
            sys.exit("Фаза 2 отменена. Для запуска без подтверждения: --yes.")

    d3_pairs = []
    t0 = time.monotonic()
    consec = 0

    def get_films(x):
        pc = fetch_person_credits(key, x, limiter, stats, today)
        return pc["films"] if pc else []

    for i, (a, b) in enumerate(pending, 1):
        try:
            path = find_d3_path(a, b, coactors, get_films,
                                lambda f: (fetch_movie_cast(key, f, limiter,
                                                            stats) or []),
                                cooccurrence, min_overlap)
        except Exception as e:  # D10: пара пропускается, прогон продолжается
            consec += 1
            r = errlog.record("d3", f"{a}->{b}", "поиск пары d=3", {}, e)
            print(f"  ERROR: d3-пара {a} -> {b} — {r} (пропущена)")
            if consec >= MASS_FAILURES:
                abort_on_mass_failures(consec, errlog)
            path = None
        else:
            consec = 0
        if path is not None:
            d3_pairs.append({"s": a, "t": b, "d": 3, "p": path})
        if i % 200 == 0 or i == len(pending):
            el = (time.monotonic() - t0) / 60.0
            print(f"  {i}/{len(pending)} (найдено d3: {len(d3_pairs)}, "
                  f"{el:.1f} мин)")
            save_bank(out_path, build_bank(pool, names, pairs_d2 + d3_pairs,
                                           photos))
    return d3_pairs


# ============================ main ============================

def parse_args(argv):
    opts = {
        "key": None, "limit": 0, "depth3": False, "yes": False,
        "selftest": False, "out": OUT_DEFAULT,
        "error_log": ERROR_LOG_DEFAULT,
        "d3_min_overlap": D3_MIN_OVERLAP,
    }
    i = 0
    while i < len(argv):
        a = argv[i]
        if a == "--selftest":
            opts["selftest"] = True
        elif a == "--depth3":
            opts["depth3"] = True
        elif a == "--yes":
            opts["yes"] = True
        elif a in ("-h", "--help"):
            print(__doc__)
            sys.exit(0)
        elif a == "--limit":
            i += 1
            opts["limit"] = int(argv[i])
        elif a == "--key":
            i += 1
            opts["key"] = argv[i]
        elif a == "--out":
            i += 1
            opts["out"] = argv[i]
        elif a == "--error-log":
            i += 1
            opts["error_log"] = argv[i]
        elif a == "--d3-min-overlap":
            i += 1
            opts["d3_min_overlap"] = int(argv[i])
        else:
            sys.exit(f"Неизвестный аргумент: {a} (см. --help)")
        i += 1
    return opts


def main() -> None:
    try:  # D10: кодировка консоли (cp866/cp1251) не роняет прогон
        sys.stdout.reconfigure(errors="replace")
    except Exception:
        pass
    opts = parse_args(sys.argv[1:])
    if opts["selftest"]:
        selftest()
        return
    key = load_key(opts["key"])
    pool = POOL[:opts["limit"]] if opts["limit"] > 0 else POOL
    if len(pool) < 2:
        sys.exit("Нужно минимум 2 актёра: --limit >= 2.")
    if opts["limit"] > 0:
        print(f"СМОК-РЕЖИМ: только первые {len(pool)} актёров (банк НЕ полный)!")

    limiter, stats = RateLimiter(), Stats()
    errlog = ErrorLog(opts["error_log"])
    print(f"Лог ошибок: {errlog.path} (D10: отдельные ошибки — пропуск+лог)")
    today = date.today()  # D20: фильтр невышедших (release_date > сегодня)
    (filmographies, casts, coactors, pairs_d2, d1_count,
     names, cooccurrence, photos) = run_phase1(key, pool, limiter, stats,
                                               errlog, today)
    save_bank(opts["out"], build_bank(pool, names, pairs_d2, photos))

    total = len(pool) * (len(pool) - 1)
    placeholders = sum(1 for a in pool if names.get(a, "").startswith("Actor "))
    print("\n=== БАНК ПАР: СТАТИСТИКА ===")
    print(f"Актёров в пуле: {len(pool)}")
    print(f"Запросы: сеть={stats.network}, кэш={stats.cache_hits}, "
          f"время={stats.elapsed_min():.1f} мин")
    print(f"Пар d=1 (общий фильм, в банк не попадают): {d1_count}")
    print(f"Пар d=2 в банке: {len(pairs_d2)}/{total} "
          f"({100.0 * len(pairs_d2) / total:.1f}%)")
    print(f"Пар без d=2 (онлайн-BFS, либо --depth3): "
          f"{total - d1_count - len(pairs_d2)}")
    print(f"Имён-заглушек: {placeholders} из {len(pool)} "
          f"(D13: >0 — данные/сеть портят имена)")
    print(f"Фото в банке (раздел photos): {len(photos)} из {len(pool)}")
    if not photos:
        print("WARNING (D16/D19): в банке нет фото (0 из "
              f"{len(pool)}) — при старте игры в auto-режиме у всех "
              "актёров будет плейсхолдер вместо фото (на телефоне "
              "маскирует fallback D17). Проверь: версия скрипта с "
              "фиксом D19 — profile_path из cast[] movie_credits "
              "(версия 08ff9ac, до D19, НЕдостаточна) — и что в cast[] "
              "ответов movie_credits есть непустые profile_path.")
    print(f"Выход: {opts['out']}")

    if opts["depth3"]:
        d3_pairs = run_phase2(key, pool, filmographies, coactors, cooccurrence,
                              pairs_d2, limiter, stats, opts["d3_min_overlap"],
                              opts["out"], names, opts["yes"], errlog, photos,
                              today=today)
        print(f"\nПар d=3 в банке: {len(d3_pairs)} (всего "
              f"{len(pairs_d2) + len(d3_pairs)}; запросов всего="
              f"{stats.network}, время={stats.elapsed_min():.1f} мин)")

    print()
    print(errlog.summary())
    errlog.write_summary()


if __name__ == "__main__":
    main()