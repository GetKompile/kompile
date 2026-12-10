/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.channel.runtime;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * Pure-JDK AES-256-GCM cipher interoperable with {@code TokenEncryptionService}.
 * Reads and publishes {@code <dataDir>/config/oauth-encryption.key} so channel secrets
 * persisted by the slim harness, standalone CLI, and admin console share one key format.
 */
public final class ChannelSecretCipher {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH = 128;
    private static final int AES_KEY_SIZE = 256;
    private static final Object KEY_INIT_MONITOR = new Object();

    private final SecretKey secretKey;
    private final SecureRandom random = new SecureRandom();

    public ChannelSecretCipher(Path dataDir, String configuredBase64Key) {
        try {
            this.secretKey = loadOrGenerateKey(dataDir, configuredBase64Key);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize channel secret cipher", e);
        }
    }

    public String encrypt(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return null;
        }
        try {
            byte[] iv = new byte[GCM_IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH, iv));
            byte[] cipherText = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buffer = ByteBuffer.allocate(iv.length + cipherText.length);
            buffer.put(iv);
            buffer.put(cipherText);
            return Base64.getEncoder().encodeToString(buffer.array());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt channel secret", e);
        }
    }

    public String decrypt(String encryptedText) {
        if (encryptedText == null || encryptedText.isEmpty()) {
            return null;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encryptedText);
            ByteBuffer buffer = ByteBuffer.wrap(decoded);
            byte[] iv = new byte[GCM_IV_LENGTH];
            buffer.get(iv);
            byte[] cipherText = new byte[buffer.remaining()];
            buffer.get(cipherText);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decrypt channel secret", e);
        }
    }

    private static SecretKey loadOrGenerateKey(Path dataDir, String configuredBase64Key) throws Exception {
        String envKey = configuredBase64Key != null && !configuredBase64Key.isBlank()
                ? configuredBase64Key.trim()
                : System.getenv("KOMPILE_OAUTH_KEY");
        if (envKey != null && !envKey.isBlank()) {
            return decodeKey(envKey.trim());
        }
        Path keyFile = dataDir.resolve("config").resolve("oauth-encryption.key");
        Path lockFile = keyFile.resolveSibling(keyFile.getFileName() + ".lock");
        synchronized (KEY_INIT_MONITOR) {
            Files.createDirectories(keyFile.getParent());
            try (FileChannel channel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var ignored = channel.lock()) {
                restrictPermissions(lockFile);
                if (Files.isRegularFile(keyFile)) {
                    restrictPermissions(keyFile);
                    return decodeKey(Files.readString(keyFile, StandardCharsets.UTF_8).trim());
                }
                KeyGenerator keyGen = KeyGenerator.getInstance("AES");
                keyGen.init(AES_KEY_SIZE, new SecureRandom());
                SecretKey created = keyGen.generateKey();
                try {
                    publishKey(created, keyFile);
                    return created;
                } catch (FileAlreadyExistsException raced) {
                    restrictPermissions(keyFile);
                    return decodeKey(Files.readString(keyFile, StandardCharsets.UTF_8).trim());
                }
            }
        }
    }

    private static SecretKey decodeKey(String base64) {
        byte[] bytes = Base64.getDecoder().decode(base64);
        if (bytes.length != 32) {
            throw new IllegalStateException("Expected 256-bit AES key for channel secrets");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    private static void publishKey(SecretKey key, Path keyFile) throws IOException {
        Path temp = Files.createTempFile(keyFile.getParent(), ".oauth-key-", ".tmp");
        try {
            Files.writeString(temp, Base64.getEncoder().encodeToString(key.getEncoded()),
                    StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            restrictPermissions(temp);
            try {
                Files.createLink(keyFile, temp);
                return;
            } catch (FileAlreadyExistsException e) {
                throw e;
            } catch (UnsupportedOperationException | IOException ignored) {
                // Fall back to move.
            }
            try {
                Files.move(temp, keyFile, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, keyFile);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void restrictPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            path.toFile().setReadable(false, false);
            path.toFile().setWritable(false, false);
            path.toFile().setReadable(true, true);
            path.toFile().setWritable(true, true);
        }
    }
}
