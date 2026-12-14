package com.zrlog.plugin.backup.service;

import com.zrlog.plugin.backup.model.RestoreDrillResult;
import com.zrlog.plugin.backup.scheduler.BackupJob;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.*;

public class SqliteBackupTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();

    private String url(Path db) {
        return "jdbc:sqlite:" + db + "?journal_mode=WAL&busy_timeout=10000&foreign_keys=on&synchronous=NORMAL";
    }

    static void seed(Statement sql) throws Exception {
        sql.execute("pragma wal_autocheckpoint=0");
        for (String table : List.of("log", "log_version", "log_draft", "user", "comment", "website", "plugin_data")) {
            sql.execute("create table " + table + "(id integer primary key, value text)");
            sql.execute("insert into " + table + " values (1,'before')");
        }
        sql.execute("alter table website add column name text");
        sql.execute("update website set name='zrlogSqlVersion', value='34'");
    }

    @Test
    public void walSnapshotSurvivesLaterEditsAndRestoresWithoutOverwrite() throws Exception {
        Path dir = files.newFolder("site with spaces").toPath();
        Path db = dir.resolve("zrlog.db");
        Path restored = dir.resolve("restored.db");
        assertFalse(BackupJob.isSqlFile(db.toFile()));
        try (var connection = DriverManager.getConnection(url(db)); var sql = connection.createStatement()) {
            seed(sql);
            assertTrue(Files.size(dir.resolve("zrlog.db-wal")) > 0);
            var backup = SqliteBackup.create(url(db), dir, null).getFile();
            assertTrue(BackupJob.isSqlFile(backup));
            sql.execute("update log_draft set value='later'");
            var result = new RestoreDrillResult();
            assertThrows(IOException.class, () -> SqliteBackup.restore(backup.toPath(),null,db,result));
            SqliteBackup.restore(backup.toPath(), null, restored, result);
            assertEquals(7, result.getRestoredTableCount());
            assertEquals(6, result.getRestoredCoreRowCount());
            try (var copy = DriverManager.getConnection(url(restored));
                 var query = copy.createStatement();
                 var row = query.executeQuery("select value from log_draft")) {
                assertTrue(row.next());
                assertEquals("before", row.getString(1));
            }
            try (var row = sql.executeQuery("select value from log_draft")) {
                assertTrue(row.next());
                assertEquals("later", row.getString(1));
            }
            Properties properties = new Properties();
            properties.setProperty("jdbcUrl", url(db));
            new RestoreDrillService().restoreAndVerify(backup, null, properties, result);
            Files.write(backup.toPath(), new byte[]{1,2,3});
            assertThrows(IOException.class, () -> SqliteBackup.restore(backup.toPath(), null, dir.resolve("bad.db"), result));
            assertFalse(Files.exists(dir.resolve("bad.db")));
        }
    }

    @Test
    public void incompatibleSchemaAndExistingJournalCannotBecomeRestoreTargets() throws Exception {
        Path dir = files.newFolder().toPath();
        Path source = dir.resolve("source.db");
        Path target = dir.resolve("next.db");
        try (var connection = DriverManager.getConnection(url(source)); var sql = connection.createStatement()) {
            seed(sql);
            var backup = SqliteBackup.create(url(source), dir, null).getFile();
            Path journal = Files.writeString(dir.resolve("next.db-wal"), "keep");
            assertThrows(IOException.class, () -> SqliteBackup.restore(backup.toPath(), null, target, new RestoreDrillResult()));
            assertFalse(Files.exists(target));
            assertEquals("keep", Files.readString(journal));
            sql.execute("update website set value='35'");
            assertThrows(IOException.class, () -> SqliteBackup.create(url(source), dir, null));
            try (var files = Files.list(dir)) {
                assertEquals(1L, files.filter(path -> SqliteBackup.matches(path.toFile())).count());
            }
        }
    }

    @Test
    public void encryptedSnapshotRequiresTheCorrectPassword() throws Exception {
        Path dir = files.newFolder().toPath();
        Path source = dir.resolve("site.db");
        Path target = dir.resolve("next.db");
        try (var connection = DriverManager.getConnection(url(source)); var sql = connection.createStatement()) {
            seed(sql);
        }
        var file = SqliteBackup.create(url(source), dir, "correct").getFile();
        assertTrue(file.getName().endsWith(".sqlite.encrypted"));
        var result = new RestoreDrillResult();
        assertThrows(IOException.class, () -> SqliteBackup.restore(file.toPath(), "incorrect", target, result));
        assertFalse(Files.exists(target));
        SqliteBackup.restore(file.toPath(), "correct", target, result);
        assertEquals(6, result.getRestoredCoreRowCount());
        assertTrue(Files.size(target) > 0);
    }
}
