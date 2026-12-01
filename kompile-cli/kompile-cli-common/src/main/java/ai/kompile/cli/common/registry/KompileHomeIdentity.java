/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.common.registry;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistent, non-secret identity for a physical Kompile home directory
 * ({@code <kompile-home>/peer/home-id}).
 *
 * <p>Used to distinguish genuinely separate Kompile profiles/hosts from duplicate
 * instances sharing the same Kompile home folder (including across symlinks,
 * bind mounts, NFS shares, or multiple web harness processes on the same host).
 * The {@code peer/} directory is never synced across peers, so each distinct
 * Kompile home retains its own unique {@code homeId}.</p>
 */
public record KompileHomeIdentity(String homeId, String canonicalPath, String hostname) {

    private static final String PEER_DIR = "peer";
    private static final String HOME_ID_FILE = "home-id";

    /** Returns the path to the persistent home-id marker file under {@code kompileHome}. */
    public static Path idFile(Path kompileHome) {
        return kompileHome.toAbsolutePath().normalize().resolve(PEER_DIR).resolve(HOME_ID_FILE);
    }

    /**
     * Loads the persistent {@code homeId} for {@code kompileHome}, creating it atomically
     * if absent. Safe under concurrent first-start by multiple processes pointing at the
     * same Kompile home directory.
     */
    public static KompileHomeIdentity loadOrCreate(Path kompileHome) throws IOException {
        Path canonical = canonicalize(kompileHome);
        Path file = idFile(canonical);
        Optional<String> existing = readValidId(file);
        if (existing.isPresent()) {
            return new KompileHomeIdentity(existing.get(), canonical.toString(), localHostname());
        }
        Files.createDirectories(file.getParent());
        String generated = UUID.randomUUID().toString();
        try {
            Files.writeString(file, generated + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return new KompileHomeIdentity(generated, canonical.toString(), localHostname());
        } catch (FileAlreadyExistsException race) {
            Optional<String> winner = readValidId(file);
            if (winner.isPresent()) {
                return new KompileHomeIdentity(winner.get(), canonical.toString(), localHostname());
            }
            // File existed but was empty/corrupt — overwrite cleanly.
            Files.writeString(file, generated + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return new KompileHomeIdentity(generated, canonical.toString(), localHostname());
        }
    }

    /** Reads the existing {@code homeId} without creating files or directories. */
    public static Optional<String> readIfPresent(Path kompileHome) {
        if (kompileHome == null) return Optional.empty();
        return readValidId(idFile(canonicalize(kompileHome)));
    }

    /**
     * Returns {@code true} when {@code homeA} and {@code homeB} refer to the same physical
     * Kompile home directory — either via canonical real path equality (resolving symlinks)
     * or via matching persisted {@code peer/home-id} markers (handling bind/NFS mounts).
     */
    public static boolean isSameKompileHome(Path homeA, Path homeB) {
        if (homeA == null || homeB == null) return false;
        Path canonA = canonicalize(homeA);
        Path canonB = canonicalize(homeB);
        if (canonA.equals(canonB)) {
            return true;
        }
        try {
            if (Files.exists(canonA) && Files.exists(canonB) && Files.isSameFile(canonA, canonB)) {
                return true;
            }
        } catch (IOException ignored) {
            // Fall through to home-id comparison.
        }
        Optional<String> idA = readIfPresent(canonA);
        Optional<String> idB = readIfPresent(canonB);
        return idA.isPresent() && idB.isPresent() && idA.get().equals(idB.get());
    }

    /** Canonicalizes a path using {@link Path#toRealPath} when present, else absolute normalized path. */
    public static Path canonicalize(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        if (Files.exists(abs)) {
            try {
                return abs.toRealPath();
            } catch (IOException ignored) {
                return abs;
            }
        }
        return abs;
    }

    /** Best-effort local hostname for diagnostic display (never used as a security boundary). */
    public static String localHostname() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) {
                return host.trim();
            }
        } catch (IOException ignored) {
            // Fallback below.
        }
        return "unknown-host";
    }

    private static Optional<String> readValidId(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty() || raw.length() > 128) {
                return Optional.empty();
            }
            if (!raw.matches("[A-Za-z0-9._-]+")) {
                return Optional.empty();
            }
            return Optional.of(raw);
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }
}
