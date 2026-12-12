package com.kinonit.etl.db;

import com.kinonit.etl.env.Env;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/**
 * B0: проверка подключения к локальному Postgres по {@code tools/.env}
 * + смоук CREATE/DROP таблицы.
 *
 * <p>Шаги: (1) подключение к служебной БД {@code postgres} — версия сервера,
 * права; (2) БД {@code kinonit} существует; (3) в {@code kinonit}:
 * CREATE TABLE → INSERT/SELECT → DROP (смоук-таблица {@code _smoke_b0}).
 *
 * <p>Выход: 0 — всё зелёное, 1 — проблема (с подсказкой).
 */
public final class CheckDb {

    private CheckDb() {
    }

    public static void main(String[] args) {
        Env env = Env.load();
        String host = env.get("PGHOST", "localhost");
        String port = env.get("PGPORT", "5432");
        String user = env.get("PGUSER", "kinonit");
        String db = env.get("PGDATABASE", "kinonit");
        String password = env.get("PGPASSWORD", "");

        System.out.println("Конфиг: " + (env.path() != null ? env.path() : "файла tools/.env не найдено — только env процесса"));
        System.out.println("Подключаемся: jdbc:postgresql://" + host + ":" + port + "/" + db
                + " (user=" + user + ", пароль " + (password.isEmpty() ? "пустой" : "задан") + ")");

        // Шаг 1: служебная БД postgres — версия и существование kinonit.
        String maintUrl = "jdbc:postgresql://" + host + ":" + port + "/postgres";
        String[] version;
        Boolean kinonitExists;
        try (Connection c = connect(maintUrl, user, password)) {
            version = serverInfo(c);
            kinonitExists = checkDatabaseExists(c, db);
        } catch (SQLException e) {
            die(hintFor(maintUrl, e));
            return; // не должно выполняться
        }

        System.out.println("OK  сервер: " + version[0] + " (user " + version[1] + ")");
        if (!kinonitExists) {
            System.out.println("FAIL БД '" + db + "' не существует.");
            System.out.println("      Создайте её (пользователь): например");
            System.out.println("      psql: CREATE DATABASE " + db + ";  — или параметр POSTGRES_DB=" + db + " при установке.");
            System.exit(1);
        }
        System.out.println("OK  БД '" + db + "' существует");

        // Шаг 2: смоук CREATE/DROP в самой kinonit.
        String url = "jdbc:postgresql://" + host + ":" + port + "/" + db;
        try (Connection c = connect(url, user, password)) {
            smoke(c);
        } catch (SQLException e) {
            die("Смоук CREATE/DROP в БД '" + db + "' не удался: " + e.getMessage()
                    + (e.getSQLState() != null ? " (SQLState " + e.getSQLState() + ")" : ""));
            return;
        }
        System.out.println("OK  смоук: CREATE TABLE _smoke_b0 → INSERT/SELECT → DROP");
        System.out.println("B0 ЗЕЛЁНЫЙ: подключение и CREATE/DROP работают. Можно к B1 (схема v1.3).");
    }

    private static Connection connect(String url, String user, String password) throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", user);
        if (!password.isEmpty()) {
            p.setProperty("password", password);
        }
        p.setProperty("connectTimeout", "5");
        p.setProperty("socketTimeout", "10");
        try {
            return DriverManager.getConnection(url, p);
        } catch (SQLException e) {
            if (e.getSQLState() != null && e.getSQLState().startsWith("08")) {
                throw new SQLException("Нет соединения с Postgres на " + url
                        + " — сервер не запущен или не на этом host:port? (" + e.getMessage() + ")", e.getSQLState());
            }
            if (e.getSQLState() != null && (e.getSQLState().equals("28P01") || e.getSQLState().equals("28000"))) {
                throw new SQLException("Postgres отклонил вход (ошибка авторизации) — проверьте PGUSER/PGPASSWORD "
                        + "в tools/.env. (" + e.getMessage() + ")", e.getSQLState());
            }
            throw e;
        }
    }

    private static String[] serverInfo(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            var rs = st.executeQuery("SELECT current_setting('server_version'), current_user");
            rs.next();
            return new String[]{rs.getString(1), rs.getString(2)};
        }
    }

    private static Boolean checkDatabaseExists(Connection c, String db) throws SQLException {
        try (var st = c.prepareStatement(
                "SELECT 1 FROM pg_database WHERE datname = ? AND datistemplate = false")) {
            st.setString(1, db);
            var rs = st.executeQuery();
            return rs.next();
        }
    }

    private static void smoke(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE _smoke_b0 (id INT PRIMARY KEY, note TEXT)");
            st.executeUpdate("INSERT INTO _smoke_b0 VALUES (1, 'B0 smoke')");
            var rs = st.executeQuery("SELECT count(*) FROM _smoke_b0");
            rs.next();
            long n = rs.getLong(1);
            if (n != 1) {
                throw new SQLException("Смоук: ожидался 1 ряд, получено " + n);
            }
            st.execute("DROP TABLE _smoke_b0");
            rs = st.executeQuery("SELECT count(*) FROM information_schema.tables WHERE table_name = '_smoke_b0'");
            rs.next();
            if (rs.getLong(1) != 0) {
                throw new SQLException("Смоук: таблица _smoke_b0 не удалена");
            }
        }
    }

    private static void die(String msg) {
        System.out.println("FAIL " + msg);
        System.out.println("      Подсказки: Postgres запущен? Порт 5432 слушается? tools/.env заполнен?");
        System.exit(1);
    }

    private static String hintFor(String url, SQLException e) {
        return "Подключение к " + url + " не удалось: " + e.getMessage()
                + (e.getSQLState() != null ? " (SQLState " + e.getSQLState() + ")" : "");
    }
}
