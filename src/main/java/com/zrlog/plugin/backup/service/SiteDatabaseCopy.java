package com.zrlog.plugin.backup.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Offline migration between matching SQL 34 or 35 schemas. Use an empty target. */
public final class SiteDatabaseCopy {
    private static final Set<String> TABLES = Set.of("link", "lognav", "plugin", "tag", "type", "user",
            "user_passkey", "user_passkey_challenge", "log", "log_extension_index", "comment", "log_version",
            "log_draft", "website", "oauth_client", "oauth_grant", "oauth_credential", "user_access_token",
            "assistant_task", "assistant_task_run", "assistant_notice_read");

    private SiteDatabaseCopy() {}

    public static long copy(Connection source, Connection target) throws Exception {
        String from = source.getMetaData().getDatabaseProductName();
        String to = target.getMetaData().getDatabaseProductName();
        if (from.equals(to) || !Set.of(from, to).equals(Set.of("SQLite", "MySQL")) ||
                !source.getAutoCommit() || !target.getAutoCommit()) {
            throw new SQLException("Expected separate idle SQLite and MySQL connections");
        }
        source.setAutoCommit(false);
        try {
            target.setAutoCommit(false);
            try {
                var tables = new TreeSet<>(TABLES);
                try (var sql = source.createStatement();
                     var version = sql.executeQuery("select value from website where name='zrlogSqlVersion'")) {
                    if (!version.next()) throw new SQLException("Missing SQL version");
                    if ("35".equals(version.getString(1))) tables.add("log_publication");
                    else if (!"34".equals(version.getString(1))) throw new SQLException("Expected SQL 34 or 35");
                }
                checkTables(source, from, tables);
                checkTables(target, to, tables);
                for (String table : tables) {
                    try (var query = target.createStatement();
                         var rows = query.executeQuery("select 1 from " + quote(table) + " limit 1")) {
                        if (rows.next()) throw new SQLException("Destination table is not empty: " + table);
                    }
                    if (!columns(source, table).equals(columns(target, table))) {
                        throw new SQLException("Column mismatch: " + table);
                    }
                    if (!primaryKey(source, table).equals(primaryKey(target, table))) {
                        throw new SQLException("Primary key mismatch: " + table);
                    }
                }
                long count = 0;
                for (String table : tables) count += copyTable(source, target, table);
                target.commit();
                return count;
            } catch (Exception failure) {
                target.rollback();
                throw failure;
            } finally {
                target.setAutoCommit(true);
            }
        } finally {
            source.rollback();
            source.setAutoCommit(true);
        }
    }

    private static void checkTables(Connection db, String engine, Set<String> expected) throws SQLException {
        boolean mysql = "MySQL".equals(engine);
        var names = new TreeSet<String>();
        String query = mysql
                ? "select table_name, engine from information_schema.tables where table_schema=database()"
                : "select name from sqlite_schema where type='table' and substr(name,1,7)<>'sqlite_'";
        try (var sql = db.createStatement(); var rows = sql.executeQuery(query)) {
            while (rows.next()) {
                if (mysql && !"InnoDB".equalsIgnoreCase(rows.getString(2))) {
                    throw new SQLException("Expected transactional InnoDB tables");
                }
                names.add(rows.getString(1));
            }
        }
        if (!names.equals(expected)) throw new SQLException("Unexpected tables on " + engine);
    }

    private static List<String> columns(Connection db, String table) throws SQLException {
        try (var query = db.createStatement(); var rows = query.executeQuery("select * from " + quote(table) + " limit 0")) {
            var meta = rows.getMetaData();
            var names = new ArrayList<String>();
            for (int i = 1; i <= meta.getColumnCount(); i++) names.add(quote(meta.getColumnName(i)));
            Collections.sort(names);
            return names;
        }
    }

    private static String quote(String name) throws SQLException {
        if (!name.matches("[a-zA-Z0-9_]+")) throw new SQLException("Unexpected schema identifier");
        return "`" + name + "`";
    }

    private static String primaryKey(Connection db, String table) throws SQLException {
        String engine = db.getMetaData().getDatabaseProductName();
        String query = "MySQL".equals(engine)
                ? "select column_name from information_schema.columns where table_schema=database() and table_name=? and column_key='PRI'"
                : "select name from pragma_table_info(?) where pk > 0";
        try (var keys = db.prepareStatement(query)) {
            keys.setString(1, table);
            try (var rows = keys.executeQuery()) {
                if (!rows.next()) {
                    if ("SQLite".equals(engine)) return sqliteStringKey(db, table);
                    throw new SQLException("No primary key in " + engine + "." + table);
                }
                String name = rows.getString(1);
                if (rows.next()) throw new SQLException("Unexpected composite key in " + table);
                return name;
            }
        }
    }

    // SQL 34's SQLite converter drops table-level string primary keys.
    private static String sqliteStringKey(Connection db, String table) throws SQLException {
        String key;
        switch (table) {
            case "oauth_client": key = "clientId"; break;
            case "oauth_credential": key = "hash"; break;
            case "oauth_grant":
            case "assistant_notice_read":
            case "assistant_task":
            case "assistant_task_run":
            case "user_access_token": key = "id"; break;
            default: throw new SQLException("Missing SQLite primary key in " + table);
        }
        String query = "select count(*),count(distinct " + quote(key) + ") from " + quote(table);
        try (var statement = db.createStatement(); var result = statement.executeQuery(query)) {
            if (!result.next() || result.getLong(1) != result.getLong(2)) {
                throw new SQLException("Duplicate or missing identifiers in " + table);
            }
        }
        return key;
    }

    private static long copyTable(Connection source, Connection target, String table) throws Exception {
        String key = primaryKey(source, table);
        List<String> names = columns(source, table);
        String fields = String.join(",", names);
        String select = "select " + fields + " from " + quote(table);
        String insert = "insert into " + quote(table) + "(" + fields + ") values ("
                + String.join(",", Collections.nCopies(names.size(), "?")) + ")";
        var expected = new HashMap<String, byte[]>();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int[] types = new int[names.size()];
        try (var query = source.createStatement(); var rows = query.executeQuery(select);
             var emptyQuery = target.createStatement(); var empty = emptyQuery.executeQuery(select + " limit 0");
             var write = target.prepareStatement(insert)) {
            ResultSetMetaData meta = source.getMetaData().getDatabaseProductName().equals("MySQL")
                    ? rows.getMetaData() : empty.getMetaData();
            for (int i = 0; i < types.length; i++) types[i] = meta.getColumnType(i + 1);
            int pending = 0;
            while (rows.next()) {
                for (int i = 1; i <= types.length; i++) {
                    String value = field(rows, i, types[i - 1]);
                    update(digest, value);
                    if (value != null && (types[i - 1] == Types.BIT || types[i - 1] == Types.BOOLEAN)) {
                        write.setInt(i, Integer.parseInt(value));
                    } else {
                        write.setString(i, value);
                    }
                }
                expected.put(rows.getString(key), digest.digest());
                write.addBatch();
                if (++pending == 100) {
                    write.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) write.executeBatch();
        }
        int count = expected.size();
        try (var query = target.createStatement(); var rows = query.executeQuery(select)) {
            while (rows.next()) {
                for (int i = 1; i <= types.length; i++) update(digest, field(rows, i, types[i - 1]));
                if (!Arrays.equals(expected.remove(rows.getString(key)), digest.digest())) {
                    throw new SQLException("Migration content mismatch in " + table);
                }
            }
        }
        if (!expected.isEmpty()) throw new SQLException("Missing rows in " + table);
        return count;
    }

    private static String field(ResultSet rows, int i, int type) throws SQLException {
        if (type == Types.BIT || type == Types.BOOLEAN) {
            int bit = rows.getInt(i);
            if (rows.wasNull()) return null;
            if (bit != 0 && bit != 1) throw new SQLException("Invalid boolean");
            return Integer.toString(bit);
        }
        String text = rows.getString(i);
        if (text != null && type == Types.TIMESTAMP) {
            LocalDateTime time = LocalDateTime.parse(text.replace(' ', 'T'));
            String value = time.toLocalDate() + " " + time.toLocalTime().format(java.time.format.DateTimeFormatter.ISO_LOCAL_TIME);
            return value;
        }
        return text;
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes == null ? -1 : bytes.length).array());
        if (bytes != null) digest.update(bytes);
    }
}
