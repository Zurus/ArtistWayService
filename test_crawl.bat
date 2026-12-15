@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

REM ============================================================
REM  KinoNit: сборка проекта + ТЕСТОВЫЙ краул TMDB в JSONL
REM  Файл: data\crawl\smoke.jsonl (limit 200, ~5 минут)
REM  База данных НЕ нужна: только ключ TMDB и сеть.
REM ============================================================

set "JAVA_HOME=C:\tools\jdk-21"
REM Ключ TMDB берётся из tools/.env (переменная процесса TMDB_API_KEY имеет приоритет)

echo.
echo [1/2] Сборка проекта (mvnw -s .mvn/settings.xml package)...
call mvnw.cmd -s .mvn/settings.xml package -q
if errorlevel 1 (
  echo.
  echo СБОРКА ПРОВАЛЕНА - лог выше.
  pause
  exit /b 1
)
echo Сборка OK.

echo.
echo [2/2] Тестовый краул: --limit 200 (быстрая проверка механизма)
echo       Файл: data\crawl\smoke.jsonl
echo       Ctrl+C - безопасен; продолжить - повторный запуск этого батника.
"C:\tools\jdk-21\bin\java" -jar etl\target\etl.jar crawl --out data\crawl\smoke.jsonl --limit 200
set RC=%errorlevel%
echo.
echo Краул закончен с кодом %RC% (0 = готово; 130 = Ctrl+C; 4 = массовый сбой).
if %RC%==0 (
  echo Файл готов: data\crawl\smoke.jsonl
  echo Сессии Б: "файл готов".
) else (
  echo Повтори этот же батник - краул продолжится с чекпоинта.
)
pause