package com.zrlog.plugin.backup.service;

import com.zrlog.plugin.backup.model.RestoreDrillResult;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Offline export of the installed site. Stop writers before calling create. */
public final class SiteArchive {
    private static final String DB = "conf/zrlog.db";
    private static final String DUMP = "conf/mysql.sql";
    private static final String MYSQL_INDEX = "zrlog-4.1-mysql-34.properties";
    private static final String CONFIG = "conf/db.properties";
    private static final String LOCK = "conf/install.lock";
    private static final String INDEX = "zrlog-4.1-sqlite-34.properties";
    private static final List<String> ROOTS = List.of("static/attached", "static/include/templates", "conf/plugins");

    private SiteArchive() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !List.of("create", "restore").contains(args[0])) {
            throw new IllegalArgumentException("Usage: SiteArchive create SITE ARCHIVE | restore ARCHIVE NEW_SITE");
        }
        if (System.console() == null) throw new IOException("Interactive terminal required");
        char[] secret = System.console().readPassword("Archive password: ");
        if (secret == null) throw new IOException("Password required");
        try {
            if (args[0].equals("create")) {
                create(Path.of(args[1]), Path.of(args[2]), new String(secret));
            } else {
                restore(Path.of(args[1]), Path.of(args[2]), new String(secret));
            }
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private static Path destination(Path requested) throws IOException {
        Path target = requested.toAbsolutePath().normalize();
        if (target.getParent() == null || Files.exists(target, NOFOLLOW_LINKS)) {
            throw new IOException("Destination must not already exist");
        }
        return target.getParent().toRealPath().resolve(target.getFileName());
    }

    public static void create(Path site, Path archive, String password) throws Exception {
        if (password == null || password.isBlank()) throw new IOException("Missing archive password");
        Path root = site.toRealPath();
        Path target = destination(archive);
        if (target.startsWith(root)) throw new IOException("Choose a backup path outside the site");
        Map<String, String> files = inventory(root);
        Properties config = settings(root);
        String url = config.getProperty("jdbcUrl", "");
        boolean mysql = url.startsWith("jdbc:mysql://");
        if (!mysql && !url.split("\\?", 2)[0].equals("jdbc:sqlite:" + root.resolve(DB))) {
            throw new IOException("Expected MySQL or local SQLite conf/zrlog.db");
        }
        try (var workspace = ArchiveWorkspace.open(target, true)) {
            Path work = workspace.files();
            Path snapshot = mysql ? MysqlSiteDump.create(config, work) : SqliteBackup.create(url, work, null).getFile().toPath();
            Path zip = work.resolve("snapshot.zip");
            Properties index = new Properties();
            try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
                String data = mysql ? DUMP : DB;
                index.setProperty(data, add(out, data, snapshot));
                for (var file : files.entrySet()) {
                    String name = file.getKey();
                    String hash = add(out, name, root.resolve(name));
                    if (!hash.equals(file.getValue())) throw new IOException("Site file changed: " + name);
                    index.setProperty(name, hash);
                }
                out.putNextEntry(new ZipEntry(mysql ? MYSQL_INDEX : INDEX));
                index.store(out, "ZrLog 4.1 SHA-256");
                out.closeEntry();
            }
            if (!files.equals(inventory(root))) throw new IOException("Site files changed during backup");
            Path encrypted = work.resolve("site.encrypted");
            ArchiveEncryption.encrypt(zip, encrypted, password);
            ownerOnly(encrypted);
            workspace.publish(encrypted, target);
        }
    }

    private static Properties settings(Path root) throws IOException {
        var config = new Properties();
        try (var input = Files.newInputStream(root.resolve(CONFIG), NOFOLLOW_LINKS)) {
            config.load(input);
        }
        return config;
    }

    private static Map<String, String> inventory(Path root) throws Exception {
        var files = new TreeMap<String, String>();
        for (String name : List.of("conf", "static", "static/include")) {
            if (Files.isSymbolicLink(root.resolve(name))) throw new IOException("Linked site directory: " + name);
        }
        for (String name : List.of(CONFIG, LOCK)) {
            files.put(name, digest(root.resolve(name), OutputStream.nullOutputStream()));
        }
        for (String folder : ROOTS) {
            Path path = root.resolve(folder);
            if (Files.notExists(path, NOFOLLOW_LINKS)) continue;
            if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw new IOException("Invalid directory: " + folder);
            try (var paths = Files.walk(path)) {
                var entries = paths.iterator();
                while (entries.hasNext()) {
                    Path file = entries.next();
                    if (Files.isDirectory(file, NOFOLLOW_LINKS)) continue;
                    String name = root.relativize(file).toString().replace(java.io.File.separatorChar, '/');
                    validate(name);
                    files.put(name, digest(file, OutputStream.nullOutputStream()));
                }
            }
        }
        return files;
    }

    private static String add(ZipOutputStream out, String name, Path file) throws Exception {
        out.putNextEntry(new ZipEntry(name));
        String hash = digest(file, out);
        out.closeEntry();
        return hash;
    }

    private static String digest(Path file, OutputStream out) throws Exception {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Expected regular file: " + file);
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var in = new DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), hash)) {
            in.transferTo(out);
        }
        return RestoreDrillService.hex(hash.digest());
    }

    private static void validate(String name) throws IOException {
        if (name.contains("\\") || name.contains(":") || name.indexOf('\0') >= 0 ||
                Arrays.stream(name.split("/", -1)).anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals("..")) ||
                !(List.of(DB, DUMP, LOCK, CONFIG).contains(name) || ROOTS.stream().anyMatch(path -> name.startsWith(path + "/")))) {
            throw new IOException("Invalid site path");
        }
    }

    public static void restore(Path archive, Path site, String password) throws Exception {
        Path target = destination(site);
        if (target.toString().contains("?") || !Files.isRegularFile(archive, NOFOLLOW_LINKS)) {
            throw new IOException("Invalid archive or SQLite target path");
        }
        try (var workspace = ArchiveWorkspace.open(target, false)) {
            Path work = workspace.files();
            Path zip = work.resolve("snapshot.zip");
            ArchiveEncryption.decrypt(archive, zip, password);
            Path staging = Files.createTempDirectory(work, "site-");
            try (var source = new ZipFile(zip.toFile())) {
                unpack(source, staging, Files.getFileStore(work).getUsableSpace());
            }
            Properties config = settings(staging);
            String url = config.getProperty("jdbcUrl", "");
            ownerOnly(staging.resolve(LOCK));
            ownerOnly(staging.resolve(CONFIG));
            if (Files.exists(staging.resolve(DUMP))) {
                if (!url.startsWith("jdbc:mysql://")) throw new IOException("Unexpected database type");
                ownerOnly(staging.resolve(DUMP));
                Files.move(staging.resolve(CONFIG), staging.resolve(CONFIG + ".source"));
            } else {
                if (!url.startsWith("jdbc:sqlite:")) throw new IOException("Unexpected database type");
                SqliteBackup.verify(staging.resolve(DB), new RestoreDrillResult());
                int query = url.indexOf('?');
                config.setProperty("jdbcUrl", "jdbc:sqlite:" + target.resolve(DB) + (query < 0 ? "" : url.substring(query)));
                try (var out = Files.newOutputStream(staging.resolve(CONFIG))) {
                    config.store(out, "Restored SQLite site");
                }
                ownerOnly(staging.resolve(DB));
            }
            workspace.publish(staging, target);
        }
    }

    static void unpack(ZipFile zip, Path staging, long available) throws Exception {
        var index = new Properties();
        boolean mysql = zip.getEntry(MYSQL_INDEX) != null;
        var manifest = zip.getEntry(mysql ? MYSQL_INDEX : INDEX);
        if (manifest == null) throw new IOException("Missing site archive index");
        try (var input = zip.getInputStream(manifest)) {
            index.load(input);
        }
        if (zip.size() != index.size() + 1 || index.containsKey(mysql ? DB : DUMP) ||
                !index.keySet().containsAll(List.of(mysql ? DUMP : DB, CONFIG, LOCK))) {
            throw new IOException("Incomplete site archive");
        }
        long blockSize;
        try {
            blockSize = Math.max(1L, Files.getFileStore(staging).getBlockSize());
        } catch (UnsupportedOperationException e) {
            blockSize = 1L;
        }
        // Files occupy separate allocation blocks even when their combined byte count is small.
        long remainingBlocks = available / blockSize;
        for (String name : index.stringPropertyNames()) {
            validate(name);
            var entry = zip.getEntry(name);
            if (entry == null || entry.isDirectory() || entry.getSize() < 0) throw new IOException("Missing site file: " + name);
            long blocks = entry.getSize() == 0 ? 0 : 1 + (entry.getSize() - 1) / blockSize;
            if (blocks > remainingBlocks) throw new IOException("Insufficient space for the restored site");
            remainingBlocks -= blocks;
        }
        for (String name : index.stringPropertyNames()) {
            var entry = zip.getEntry(name);
            Path file = staging.resolve(name);
            Files.createDirectories(file.getParent());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(zip.getInputStream(entry), digest);
                 var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                if (input.transferTo(out) != entry.getSize() ||
                        !index.getProperty(name).equals(RestoreDrillService.hex(digest.digest()))) {
                    throw new IOException("Site archive checksum mismatch: " + name);
                }
            }
        }
    }

    private static void ownerOnly(Path path) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
    }

}
