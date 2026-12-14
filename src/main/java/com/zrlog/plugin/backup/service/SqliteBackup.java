package com.zrlog.plugin.backup.service;

import com.zrlog.plugin.backup.model.RestoreDrillResult;
import com.zrlog.plugin.backup.scheduler.BackupResultVO;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.security.DigestInputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** SQLite database snapshots, including committed WAL pages. Never installs over a live database. */
public final class SqliteBackup {
    private static final String PREFIX = "jdbc:sqlite:";
    private static final Pattern NAME = Pattern.compile("zrlog-sqlite-[0-9]+-[0-9a-f]{64}\\.sqlite(?:\\.encrypted)?");
    private static final List<String> CORE = List.of("log", "user", "website", "comment", "log_version", "log_draft");

    private SqliteBackup() {}

    public static boolean matches(File file) {
        return NAME.matcher(file.getName()).matches() && !Files.isSymbolicLink(file.toPath());
    }

    private static Connection openReadOnly(Path path) throws Exception {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing SQLite database");
        Class.forName("org.sqlite.JDBC");
        return DriverManager.getConnection(PREFIX + path.toUri().toASCIIString() + "?mode=ro&busy_timeout=10000");
    }

    public static BackupResultVO create(String jdbcUrl, Path directory, String password) throws Exception {
        if (!jdbcUrl.startsWith(PREFIX)) throw new IllegalArgumentException("Expected a local SQLite URL");
        Path source = Path.of(jdbcUrl.substring(PREFIX.length()).split("\\?", 2)[0]);
        if (!source.isAbsolute()) throw new IOException("SQLite database path must be absolute");
        Files.createDirectories(directory);
        Path copy = Files.createTempFile(directory, ".sqlite-copy-", ".tmp");
        Path encrypted = null;
        try {
            try (Connection db = openReadOnly(source);
                 var statement = db.prepareStatement("VACUUM INTO ?")) {
                statement.setString(1, copy.toAbsolutePath().toString());
                statement.execute();
            }
            verify(copy, new RestoreDrillResult());
            Path output = copy;
            if (password != null && !password.isBlank()) {
                encrypted = Files.createTempFile(directory, ".sqlite-encrypted-", ".tmp");
                encrypt(copy, encrypted, password);
                output = encrypted;
            }
            String digest = RestoreDrillService.sha256(output.toFile());
            String name = "zrlog-sqlite-" + System.currentTimeMillis() + "-" + digest + ".sqlite"
                    + (encrypted == null ? "" : ".encrypted");
            Path file = Files.move(output, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE);
            return new BackupResultVO(file.toFile(), true, "zrlog");
        } finally {
            Files.deleteIfExists(copy);
            if (encrypted != null) Files.deleteIfExists(encrypted);
        }
    }

    public static void restore(Path backup, String password, Path target, RestoreDrillResult result) throws Exception {
        if (!matches(backup.toFile()) || !Files.isRegularFile(backup)) throw new IOException("Invalid SQLite backup");
        for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
            if (Files.exists(target.resolveSibling(target.getFileName() + suffix), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Restore target or SQLite journal already exists");
        }
        Path staging = Files.createTempFile(target.toAbsolutePath().getParent(), ".restore-", ".tmp");
        try {
            String name = backup.getFileName().toString();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(backup, LinkOption.NOFOLLOW_LINKS), digest);
                 OutputStream output = Files.newOutputStream(staging)) {
                if (name.endsWith(".encrypted")) {
                    decrypt(input, output, password);
                } else {
                    input.transferTo(output);
                }
            }
            if (!name.contains("-" + RestoreDrillService.hex(digest.digest()) + ".sqlite"))
                throw new IOException("SQLite backup checksum mismatch");
            verify(staging, result);
            Files.move(staging, target);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    static void drill(Path backup, String password, RestoreDrillResult result) throws Exception {
        Path directory = Files.createTempDirectory("zrlog-sqlite-drill-");
        Path restored = directory.resolve("zrlog.db");
        try {
            restore(backup, password, restored, result);
        } finally {
            Files.deleteIfExists(restored);
            Files.deleteIfExists(directory);
        }
    }

    static void verify(Path copy, RestoreDrillResult result) throws Exception {
        try (Connection db = openReadOnly(copy); Statement statement = db.createStatement()) {
            statement.execute("PRAGMA trusted_schema=OFF");
            try (var check = statement.executeQuery("PRAGMA integrity_check")) {
                if (!check.next() || !"ok".equals(check.getString(1))) throw new IOException("Invalid SQLite snapshot");
            }
            try (var check = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (check.next()) throw new IOException("Broken SQLite foreign keys");
            }
            int tables = 0;
            var core = new java.util.ArrayList<>(CORE);
            try (var schema = statement.executeQuery("SELECT value FROM website WHERE name='zrlogSqlVersion'")) {
                if (!schema.next()) throw new IOException("Missing SQLite schema version");
                String version = schema.getString(1);
                if ("35".equals(version)) core.add("log_publication");
                else if (!"34".equals(version)) throw new IOException("Unsupported SQLite schema version");
            }
            var required = new java.util.HashSet<>(core);
            try (var names = statement.executeQuery("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
                while (names.next()) {
                    tables++;
                    required.remove(names.getString(1));
                }
            }
            if (!required.isEmpty()) throw new IOException("Missing SQLite tables: " + required);
            long rows = 0;
            for (String table : core) {
                try (var count = statement.executeQuery("SELECT count(*) FROM `" + table + "`")) {
                    count.next();
                    rows += count.getLong(1);
                }
            }
            result.setRestoredTableCount(tables);
            result.setRestoredCoreRowCount(rows);
        }
    }

    private static Cipher cipher(int mode, byte[] header, String password) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key(password, Arrays.copyOf(header, 16)), new GCMParameterSpec(128, header, 16, 12));
        return cipher;
    }

    static SecretKeySpec key(String password, byte[] salt) throws Exception {
        if (password == null || password.isBlank()) throw new IOException("Missing backup password");
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 600000, 256);
        try {
            var key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec);
            return new SecretKeySpec(key.getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }

    private static void decrypt(InputStream input, OutputStream output, String password) throws Exception {
        if (password == null || password.isBlank()) throw new IOException("Missing backup password");
        byte[] header = input.readNBytes(28);
        if (header.length != 28) throw new IOException("Incomplete backup");
        try (var plain = new CipherInputStream(input, cipher(Cipher.DECRYPT_MODE, header, password))) {
            plain.transferTo(output);
        }
    }

    private static void encrypt(Path source, Path output, String password) throws Exception {
        byte[] header = new byte[28];
        new SecureRandom().nextBytes(header);
        try (OutputStream file = Files.newOutputStream(output)) {
            file.write(header);
            try (var encrypted = new CipherOutputStream(file, cipher(Cipher.ENCRYPT_MODE, header, password))) {
                Files.copy(source, encrypted);
            }
        }
    }
}
