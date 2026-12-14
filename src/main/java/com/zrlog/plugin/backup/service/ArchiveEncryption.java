package com.zrlog.plugin.backup.service;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Versioned envelope for site ZIPs. Authenticate each MiB before writing it to staging. */
final class ArchiveEncryption {
    private static final int MAGIC = 0x5a534101; // ZSA, format 1
    private static final int CHUNK = 1024 * 1024;
    private static final int TAG = 16;
    private static final int HEADER = Integer.BYTES + 16 + Long.BYTES;

    private ArchiveEncryption() {}

    static void encrypt(Path source, Path target, String password) throws Exception {
        transform(source, target, password, Cipher.ENCRYPT_MODE);
    }

    static void decrypt(Path source, Path target, String password) throws Exception {
        transform(source, target, password, Cipher.DECRYPT_MODE);
    }

    private static void transform(Path source, Path target, String password, int mode) throws Exception {
        boolean encrypt = mode == Cipher.ENCRYPT_MODE;
        try (var input = Files.newInputStream(source, NOFOLLOW_LINKS);
             var output = Files.newOutputStream(target, CREATE_NEW)) {
            byte[] salt = new byte[16];
            ByteBuffer header = ByteBuffer.allocate(HEADER);
            long size;
            if (encrypt) {
                size = Files.size(source);
                new SecureRandom().nextBytes(salt);
                header.putInt(MAGIC).put(salt).putLong(size);
                output.write(header.array());
            } else {
                if (input.readNBytes(header.array(), 0, HEADER) != HEADER || header.getInt() != MAGIC) {
                    throw new IOException("Unsupported site archive format");
                }
                header.get(salt);
                size = header.getLong();
            }
            if (size < 1 || size > (long) CHUNK * Integer.MAX_VALUE) throw new IOException("Invalid site archive length");
            if (!encrypt && size > Files.getFileStore(target).getUsableSpace()) {
                throw new IOException("Insufficient space to decrypt the site archive");
            }
            // Each archive has a fresh key. The counter is unique within that key.
            var key = SqliteBackup.key(password, salt);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] block = new byte[CHUNK + TAG];
            long index = 0;
            while (size > 0) {
                int length = (int) Math.min(CHUNK, size);
                int read = encrypt ? length : length + TAG;
                if (input.readNBytes(block, 0, read) != read) throw new IOException("Truncated site archive");
                byte[] nonce = ByteBuffer.allocate(12).putInt(MAGIC).putLong(index++).array();
                cipher.init(mode, key, new GCMParameterSpec(TAG * 8, nonce));
                cipher.updateAAD(header.array());
                output.write(cipher.doFinal(block, 0, read));
                size -= length;
            }
            if (input.read() != -1) throw new IOException("Unexpected trailing bytes in site archive");
        } catch (AEADBadTagException failure) {
            throw new IOException("Incorrect password or damaged site archive", failure);
        }
    }
}
