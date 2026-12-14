package com.zrlog.plugin.backup.service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Private scratch area for a single offline operation and destination. */
final class ArchiveWorkspace implements AutoCloseable {
    // Opening and closing a second descriptor can release a JVM's POSIX locks.
    private static final Set<Path> ACTIVE = ConcurrentHashMap.newKeySet();
    private final Path root;
    private final FileChannel channel;
    private final FileLock lock;

    private ArchiveWorkspace(Path root, FileChannel channel, FileLock lock) {
        this.root = root;
        this.channel = channel;
        this.lock = lock;
    }

    Path files() {
        return root.resolve("files");
    }

    void publish(Path result, Path target) throws IOException {
        if (!files().equals(result.getParent())) throw new IOException("Unexpected archive result");
        // Once the destination exists, a retry must refuse to touch it.
        try (var entries = Files.list(files())) {
            for (Path path : entries.toArray(Path[]::new)) {
                if (!path.equals(result)) clean(path);
            }
        }
        Files.move(result, target);
    }

    static ArchiveWorkspace open(Path target, boolean exporting) throws Exception {
        String prefix = exporting ? ".site-export-" : ".site-restore-";
        byte[] identity = ("ZrLog site archive 1\n" + prefix + target).getBytes(StandardCharsets.UTF_8);
        String id = RestoreDrillService.hex(MessageDigest.getInstance("SHA-256").digest(identity));
        Path root = target.resolveSibling(prefix + id);
        if (!ACTIVE.add(root)) throw new IOException("Archive operation already running");
        try {
            prepare(root, identity);
            Path marker = root.resolve("owner");
            Path files = root.resolve("files");
            if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)
                    || (Files.exists(files, NOFOLLOW_LINKS) && !Files.isDirectory(files, NOFOLLOW_LINKS)))
                throw new IOException("Unrecognized archive workspace");
            FileChannel channel = FileChannel.open(marker, READ, WRITE, NOFOLLOW_LINKS);
            try {
                FileLock lock = channel.tryLock();
                if (lock == null) throw new IOException("Archive operation already running");
                ByteBuffer recorded = ByteBuffer.allocate(identity.length);
                if (channel.size() != identity.length || channel.read(recorded) != identity.length
                        || !Arrays.equals(recorded.array(), identity))
                    throw new IOException("Archive workspace belongs to another destination");
                ArchiveWorkspace workspace = new ArchiveWorkspace(root, channel, lock);
                // A killed process releases the file lock but can leave decrypted data behind.
                clean(workspace.files());
                Files.createDirectory(workspace.files());
                return workspace;
            } catch (Exception | Error failure) {
                channel.close();
                throw failure;
            }
        } catch (Exception | Error failure) {
            ACTIVE.remove(root);
            throw failure;
        }
    }

    private static void prepare(Path root, byte[] identity) throws IOException {
        Path fresh = Files.createTempDirectory(root.getParent(), ".site-init-");
        try {
            // A previous interruption may have consumed the last free data block.
            if (Files.notExists(root, NOFOLLOW_LINKS)) {
                Files.write(fresh.resolve("owner"), identity, CREATE_NEW);
                try {
                    Files.move(fresh, root);
                    return;
                } catch (FileAlreadyExistsException exists) {
                    // Another process won the race. Check ownership and take the same lock.
                }
            }
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)
                    || !Files.getOwner(fresh).equals(Files.getOwner(root, NOFOLLOW_LINKS)))
                throw new IOException("Unrecognized archive workspace");
        } finally {
            Files.deleteIfExists(fresh.resolve("owner"));
            Files.deleteIfExists(fresh);
        }
    }

    private static void clean(Path files) throws IOException {
        if (Files.notExists(files, NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(files)) {
            var entries = paths.sorted(Comparator.reverseOrder()).iterator();
            while (entries.hasNext()) Files.delete(entries.next());
        }
    }

    @Override public void close() throws IOException {
        try {
            try (FileChannel ignored = channel; FileLock held = lock) {
                clean(files());
                // Invalidate the marker before releasing its lock and removing the empty directory.
                channel.truncate(0);
            }
            Files.delete(root.resolve("owner"));
            Files.delete(root);
        } finally {
            ACTIVE.remove(root);
        }
    }
}
