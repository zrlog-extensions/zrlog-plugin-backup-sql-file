package com.zrlog.plugin.backup.service;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class SiteArchiveTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();
    private static final String IMAGE = "static/attached/2026/封面 1.png";
    private static final List<String> ASSETS = List.of(IMAGE, "static/include/templates/theme/index.ftl",
            "conf/plugins/plugin/preferences.json", "conf/install.lock");

    private Path installed() throws Exception {
        Path site = files.newFolder("blog").toPath();
        for (String asset : ASSETS) {
            Files.createDirectories(site.resolve(asset).getParent());
            Files.writeString(site.resolve(asset), "original " + asset);
        }
        Files.writeString(site.resolve("conf/other.secret"), "excluded");
        var config = new Properties();
        String url = "jdbc:sqlite:" + site.resolve("conf/zrlog.db") + "?journal_mode=WAL";
        config.setProperty("jdbcUrl", url);
        try (var output = Files.newOutputStream(site.resolve("conf/db.properties"))) {
            config.store(output, null);
        }
        try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
            SqliteBackupTest.seed(sql);
        }
        return site;
    }

    @Test
    public void restoresContentWithIndependentDatabaseAndOnlySiteFiles() throws Exception {
        Path root = installed();
        Path backup = root.resolveSibling("backup");
        Path target = root.resolveSibling("new site");
        SiteArchive.create(root, backup, "secret");
        Files.writeString(root.resolve(IMAGE), "later");
        SiteArchive.restore(backup, target, "secret");
        for (String asset : ASSETS) assertEquals("original " + asset, Files.readString(target.resolve(asset)));
        assertFalse(Files.exists(target.resolve("conf/other.secret")));
        if (Files.getFileStore(target).supportsFileAttributeView("posix")) {
            for (Path file : List.of(backup, target.resolve("conf/db.properties"), target.resolve("conf/zrlog.db"))) {
                assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
            }
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
        }
        var copy = new Properties();
        try (var input = Files.newInputStream(target.resolve("conf/db.properties"))) {
            copy.load(input);
        }
        assertEquals("jdbc:sqlite:" + target.resolve("conf/zrlog.db") + "?journal_mode=WAL", copy.getProperty("jdbcUrl"));
        try (var db = DriverManager.getConnection(copy.getProperty("jdbcUrl")); var sql = db.createStatement()) {
            assertEquals(1, sql.executeUpdate("update log set value='after'"));
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("conf/zrlog.db"));
             var sql = db.createStatement(); var row = sql.executeQuery("select value from log")) {
            assertTrue(row.next());
            assertEquals("before", row.getString(1));
        }
        assertThrows(IOException.class, () -> SiteArchive.restore(backup, root, "secret"));
        assertThrows(IOException.class, () -> SiteArchive.create(root, backup, "secret"));
        assertEquals("later", Files.readString(root.resolve(IMAGE)));
    }

    @Test
    public void failedAuthenticationAndDamagedBackupLeaveNoPartialSite() throws Exception {
        Path root = installed();
        Path backup = root.resolveSibling("backup");
        Path target = root.resolveSibling("copy");
        assertThrows(IOException.class, () -> SiteArchive.create(root, backup, " "));
        SiteArchive.create(root, backup, "secret");
        assertThrows(IOException.class, () -> SiteArchive.restore(backup, target, "wrong"));
        assertFalse(Files.exists(target));
        byte[] data = Files.readAllBytes(backup);
        data[data.length / 2] ^= 1;
        Files.write(backup, data);
        assertThrows(IOException.class, () -> SiteArchive.restore(backup, target, "secret"));
        assertFalse(Files.exists(target));
        try (var children = Files.list(root.getParent())) {
            assertEquals(2, children.count());
        }
    }

    @Test
    public void restoresLargeFilesAndRejectsReorderedTruncatedOrAppendedChunks() throws Exception {
        Path root = installed();
        Path backup = root.resolveSibling("site.archive");
        Path target = root.resolveSibling("restored");
        byte[] block = new byte[1024 * 1024];
        var random = new java.util.Random(41L);
        try (var output = Files.newOutputStream(root.resolve(IMAGE))) {
            for (int i = 0; i < Integer.getInteger("archive.test.mib", 3); i++) {
                random.nextBytes(block);
                output.write(block);
            }
        }
        SiteArchive.create(root, backup, "secret");
        SiteArchive.restore(backup, target, "secret");
        assertEquals(RestoreDrillService.sha256(root.resolve(IMAGE).toFile()),
                RestoreDrillService.sha256(target.resolve(IMAGE).toFile()));
        Path invalid = root.resolveSibling("invalid");
        try (var file = new java.io.RandomAccessFile(backup.toFile(), "rw")) {
            long bytes = file.length();
            file.seek(bytes);
            file.write(42);
            assertThrows(IOException.class, () -> SiteArchive.restore(backup, invalid, "secret"));
            file.setLength(bytes);
            byte[] first = new byte[block.length + 16];
            byte[] second = new byte[first.length];
            file.seek(28);
            file.readFully(first);
            file.readFully(second);
            file.seek(28);
            file.write(second);
            file.write(first);
            assertThrows(IOException.class, () -> SiteArchive.restore(backup, invalid, "secret"));
            file.seek(28);
            file.write(first);
            file.write(second);
            file.setLength(bytes - 1);
            assertThrows(IOException.class, () -> SiteArchive.restore(backup, invalid, "secret"));
            assertFalse(Files.exists(invalid));
        }
    }

    @Test
    public void protectsActiveArchiveAndIgnoresUnrelatedWorkspaces() throws Exception {
        Path root = installed();
        Path target = root.resolveSibling("one.zsa");
        Path unrelated = Files.createTempDirectory(root.getParent(), ".site-export-");
        Path sentinel = Files.writeString(unrelated.resolve("snapshot.zip"), "unrelated");
        try (var work = ArchiveWorkspace.open(target, true)) {
            var zip = Files.writeString(work.files().resolve("snapshot.zip"), "in progress");
            assertThrows(IOException.class, () -> SiteArchive.create(root, target, "secret"));
            assertEquals("in progress", Files.readString(zip));
            assertFalse(Files.exists(target));
            SiteArchive.create(root, root.resolveSibling("two.zsa"), "secret");
            assertEquals("in progress", Files.readString(zip));
        }
        SiteArchive.create(root, target, "secret");
        assertEquals("unrelated", Files.readString(sentinel));
    }

    @Test
    public void removesPlaintextBeforePublishingAndNeverReplacesAnExistingTarget() throws Exception {
        Path target = files.getRoot().toPath().resolve("backup");
        try (var work = ArchiveWorkspace.open(target, true)) {
            Path zip = Files.writeString(work.files().resolve("snapshot.zip"), "plaintext");
            Path result = Files.writeString(work.files().resolve("site.encrypted"), "ciphertext");
            Files.writeString(target, "existing");
            assertThrows(IOException.class, () -> work.publish(result, target));
            assertFalse(Files.exists(zip));
            assertEquals("existing", Files.readString(target));
            assertEquals("ciphertext", Files.readString(result));
        }
    }

    @Test
    public void refusesUnknownOrLinkedStagingArea() throws Exception {
        Path root = installed();
        Path target = root.resolveSibling("restored");
        Path workspace;
        byte[] marker;
        try (var work = ArchiveWorkspace.open(target, false)) {
            workspace = work.files().getParent();
            marker = Files.readAllBytes(workspace.resolve("owner"));
        }
        Files.createDirectory(workspace);
        Files.writeString(workspace.resolve("owner"), "unrecognized");
        Path temp = Files.createDirectory(workspace.resolve("files"));
        Path important = Files.writeString(temp.resolve("snapshot.zip"), "unrelated");
        assertThrows(IOException.class, () -> ArchiveWorkspace.open(target, false));
        assertEquals("unrelated", Files.readString(important));
        Path moved = Files.move(temp, workspace.resolveSibling("other"));
        Files.createSymbolicLink(temp, moved);
        Files.write(workspace.resolve("owner"), marker);
        assertThrows(IOException.class, () -> ArchiveWorkspace.open(target, false));
        assertEquals("unrelated", Files.readString(moved.resolve("snapshot.zip")));
    }

    @Test
    public void rejectsLinksAndOverlappingLocations() throws Exception {
        Path root = installed();
        Path backup = root.resolveSibling("backup");
        assertThrows(IOException.class, () -> SiteArchive.create(root, root.resolve("backup"), "secret"));
        Files.createSymbolicLink(root.resolve("static/attached/link"), root.resolve("conf"));
        assertThrows(IOException.class, () -> SiteArchive.create(root, backup, "secret"));
        assertFalse(Files.exists(backup));
    }

    @Test
    public void rejectsInvalidPathsAndExhaustedSpaceBeforeWritingFiles() throws Exception {
        for (String entry : List.of("static/attached/../../../outside", "conf/plugins/..\\secret",
                "/conf/install.lock", "conf/db.properties.x", IMAGE)) {
            Path archive = files.newFile().toPath();
            Path target = files.newFolder().toPath();
            var index = new Properties();
            try (var out = new ZipOutputStream(Files.newOutputStream(archive))) {
                for (String name : List.of("conf/install.lock", "conf/zrlog.db", "conf/db.properties", entry)) {
                    out.putNextEntry(new ZipEntry(name));
                    out.write(42);
                    index.setProperty(name, "invalid");
                }
                out.putNextEntry(new ZipEntry("zrlog-4.1-sqlite-34.properties"));
                index.store(out, null);
            }
            try (var zip = new ZipFile(archive.toFile())) {
                boolean valid = entry.equals(IMAGE);
                IOException failure = assertThrows(IOException.class, () -> SiteArchive.unpack(zip, target, valid ? 0 : Long.MAX_VALUE));
                assertTrue(failure.getMessage().contains(valid ? "Insufficient space" : "Invalid site path"));
                if (valid) {
                    long blockSize = Files.getFileStore(target).getBlockSize();
                    // Four one-byte files need four blocks. Fail before writing even the first one.
                    assertTrue(assertThrows(IOException.class, () -> SiteArchive.unpack(zip, target, 4 * blockSize - 1))
                            .getMessage().contains("Insufficient space"));
                }
                try (var children = Files.list(target)) {
                    assertEquals(0, children.count());
                }
                if (valid) assertTrue(assertThrows(IOException.class, () -> SiteArchive.unpack(zip, target,
                        4 * Files.getFileStore(target).getBlockSize()))
                        .getMessage().contains("checksum mismatch"));
            }
        }
    }
}
