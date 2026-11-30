package org.example;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Set;

final class LocalSecrets {
    private static final byte[] MAGIC = "LectureNotes/AES/GCM/1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> KEY_PERMISSIONS = PosixFilePermissions.fromString("rw-------");

    static boolean isLocalBlob(byte[] data) {
        return data.length >= MAGIC.length && Arrays.equals(data, 0, MAGIC.length, MAGIC, 0, MAGIC.length);
    }

    static byte[] protect(byte[] data) throws IOException {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(data);
            return ByteBuffer.allocate(MAGIC.length + nonce.length + ciphertext.length)
                    .put(MAGIC).put(nonce).put(ciphertext).array();
        } catch (GeneralSecurityException error) {
            throw new IOException("Не удалось зашифровать секрет.", error);
        }
    }

    static byte[] unprotect(byte[] data) throws IOException {
        int offset = MAGIC.length + NONCE_BYTES;
        if (data.length < offset + TAG_BITS / Byte.SIZE) throw new IOException("Повреждён сохранённый секрет.");
        byte[] nonce = Arrays.copyOfRange(data, MAGIC.length, offset);
        try {
            return cipher(Cipher.DECRYPT_MODE, nonce).doFinal(data, offset, data.length - offset);
        } catch (GeneralSecurityException | NoSuchFileException error) {
            throw new IOException("Не удалось открыть сохранённый секрет. Введите его заново.", error);
        }
    }

    private static Cipher cipher(int mode, byte[] nonce) throws IOException, GeneralSecurityException {
        byte[] key = key(mode == Cipher.ENCRYPT_MODE);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(MAGIC);
            return cipher;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static byte[] key(boolean create) throws IOException {
        Path directory = LibraryLocation.forCurrentUser().defaultDirectory().resolve("secrets");
        if (create) {
            Files.createDirectories(directory.getParent());
            try {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS));
            } catch (FileAlreadyExistsException ignored) { }
        }
        var folder = Files.readAttributes(directory, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!folder.isDirectory() || !folder.permissions().equals(DIRECTORY_PERMISSIONS)) {
            throw new IOException("Защищённый каталог для ключа должен иметь права 0700: " + directory);
        }
        Path target = directory.resolve("local.key");
        if (create && Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) createKey(directory, target);
        var attributes = Files.readAttributes(target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !attributes.owner().equals(folder.owner())
                || !attributes.permissions().equals(KEY_PERMISSIONS)) {
            throw new IOException("Файл ключа должен принадлежать владельцу защищённого каталога и иметь права 0600.");
        }
        try (var input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            byte[] key = input.readNBytes(KEY_BYTES + 1);
            if (key.length != KEY_BYTES) throw new IOException("Повреждён локальный ключ шифрования.");
            return key;
        }
    }

    private static void createKey(Path directory, Path target) throws IOException {
        Path temporary = Files.createTempFile(directory, "key-", ".tmp",
                PosixFilePermissions.asFileAttribute(KEY_PERMISSIONS));
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        try {
            Files.write(temporary, key, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            // Publish the complete key without replacing a key created by another instance.
            Files.createLink(target, temporary);
        } catch (FileAlreadyExistsException ignored) {
        } finally {
            Arrays.fill(key, (byte) 0);
            Files.deleteIfExists(temporary);
        }
    }
}
