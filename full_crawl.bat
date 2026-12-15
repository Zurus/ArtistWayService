@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

REM ============================================================
REM  KinoNit: сборка проекта + ПОЛНЫЙ краул TMDB в JSONL (bulk)
REM  Файл: data\crawl\bulk.jsonl (24-30 часов, 15-25 ГБ)
REM  До старта: VPN включён, ПК не уходит в сон.
REM  Ctrl+C - безопасен; продолжить - повторный запуск батника.
REM ============================================================

set "JAVA_HOME=C:\tools\jdk-21"
REM Ключ TMDB берётся из tools/.env (переменная процесса TMDB_API_KEY имеет приоритет)

echo.
echo !!! ПОЛНЫЙ BULK = 24-30 ЧАСОВ.
echo !!! Проверь: VPN включён; питание ПК - "никогда не уснуть".
echo Нажми Enter, чтобы начать...
pause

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
echo [2/2] Полный краул: data\crawl\bulk.jsonl (24-30 часов)
echo       Прогресс пишется в этот терминал; Ctrl+C - безопасный стоп.
"C:\tools\jdk-21\bin\java" -jar etl\target\etl.jar crawl
set RC=%errorlevel%
echo.
echo Краул закончен с кодом %RC% (0 = готово; 130/4 = стоп - повтори батник для resume).
echo Через 1-2 часа после старта напиши сессии Б: "mid-bulk-чек".
pause
exit /b %RC%