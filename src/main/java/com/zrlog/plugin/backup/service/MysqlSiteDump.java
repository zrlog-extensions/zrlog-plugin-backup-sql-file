package com.zrlog.plugin.backup.service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** Export the configured schema only. Neither command arguments nor the dump contain the JDBC password. */
final class MysqlSiteDump {
    private MysqlSiteDump() {}

    static Path create(Properties config, Path work) throws Exception {
        String url = config.getProperty("jdbcUrl");
        URI uri = URI.create(url.substring("jdbc:".length()));
        String user = config.getProperty("user");
        String password = config.getProperty("password", "");
        if (uri.getHost() == null || user == null || uri.getUserInfo() != null ||
                !uri.getPath().matches("/[A-Za-z0-9_][A-Za-z0-9_-]*")) {
            throw new IOException("Expected a single MySQL host and database");
        }
        String database = uri.getPath().substring(1);
        Class.forName("com.mysql.cj.jdbc.Driver");
        try (var db = DriverManager.getConnection(url, user, password); var statement = db.createStatement();
             var rows = statement.executeQuery("select database(), value, exists(select 1 from information_schema.tables "
                     + "where table_schema=database() and table_name='log_publication' and table_type='BASE TABLE') "
                     + "from website where name='zrlogSqlVersion'")) {
            if (!rows.next() || !database.equals(rows.getString(1)) ||
                    !("34".equals(rows.getString(2)) || ("35".equals(rows.getString(2)) && rows.getBoolean(3)))) {
                throw new IOException("Unexpected MySQL database or schema version");
            }
        }
        Path dump = work.resolve("mysql.sql");
        Path client = Files.createTempFile(work, "mysql-", ".cnf");
        try {
            Files.writeString(client, "[client]\nuser=" + option(user) + "\npassword=" + option(password) + "\n");
            var builder = new ProcessBuilder("mysqldump", "--defaults-file=" + client,
                    "--protocol=TCP", "--host=" + uri.getHost(), "--port=" + (uri.getPort() < 0 ? 3306 : uri.getPort()),
                    "--default-character-set=utf8mb4", "--single-transaction", "--no-tablespaces",
                    "--set-gtid-purged=OFF", "--hex-blob", database);
            builder.environment().remove("MYSQL_PWD");
            var process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(dump.toFile()).start();
            try {
                if (!process.waitFor(30, TimeUnit.MINUTES) || process.exitValue() != 0 || Files.size(dump) == 0) {
                    throw new IOException("MySQL export failed or timed out");
                }
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        } finally {
            Files.deleteIfExists(client);
        }
        return dump;
    }

    private static String option(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }
}
