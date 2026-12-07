/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Versioned, checksum-verified installation lifecycle for a Kompile spin. */
public final class SpinInstallation {
    public static final String CURRENT_FILE = "current";
    public static final String PREVIOUS_FILE = "previous";

    private SpinInstallation() { }

    public static Installed install(Path archive, Path requestedHome) throws IOException {
        return install(archive, requestedHome, null, null);
    }

    public static Installed install(Path archive, Path requestedHome,
                                    Path signature, Path trustedPublicKey) throws IOException {
        if (archive == null) throw new IOException("spin archive is required");
        if (trustedPublicKey == null) {
            if (signature != null) {
                throw new IOException("A spin signature requires a trusted publisher public key");
            }
            return installArchive(archive, requestedHome, null);
        }
        Path sidecar = signature == null
                ? SpinSignature.defaultSignaturePath(archive) : signature;
        try (SpinSignature.VerifiedArchive verified = SpinSignature.stageVerified(
                archive, sidecar, trustedPublicKey)) {
            return installArchive(verified.archive(), requestedHome, verified.verification());
        }
    }

    private static Installed installArchive(Path archive, Path requestedHome,
                                            SpinSignature.Verification publisher) throws IOException {
        SpinArchive.Identity identity = SpinArchive.readIdentity(archive);
        Path home = requestedHome == null ? defaultHome(identity.id())
                : requestedHome.toAbsolutePath().normalize();
        rejectSymlinkComponents(home, "spin home");
        Files.createDirectories(home);
        Path installLock = home.resolve(".spin-install.lock");
        rejectSymlinkComponents(installLock, "spin install lock");
        try (FileChannel channel = FileChannel.open(installLock,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            return installLocked(archive, identity, home, publisher);
        }
    }

    private static Installed installLocked(
            Path archive, SpinArchive.Identity identity, Path home,
            SpinSignature.Verification publisher) throws IOException {
        Path componentsRoot = home.resolve("components");
        rejectSymlinkComponents(componentsRoot, "spin components directory");
        if (Files.isDirectory(componentsRoot, LinkOption.NOFOLLOW_LINKS)) {
            try (var components = Files.list(componentsRoot)) {
                boolean hasAnotherSpin = components
                        .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                        .anyMatch(path -> !path.getFileName().toString().equals(identity.id()));
                if (hasAnotherSpin) {
                    throw new IOException("Spin home already belongs to another spin: " + home);
                }
            }
        }
        Path componentRoot = componentsRoot.resolve(identity.id()).normalize();
        requireWithin(home, componentRoot);
        Path releases = componentRoot.resolve("releases");
        rejectSymlinkComponents(releases, "spin release directory");
        Files.createDirectories(releases);
        String releaseId = identity.version() + "-" + identity.contentSha256().substring(0, 12);
        Path release = releases.resolve(releaseId).normalize();
        requireWithin(releases, release);
        Path staging = releases.resolve(".staging-" + UUID.randomUUID()).normalize();

        SpinDefinition extracted;
        try {
            extracted = SpinArchive.extractVerified(archive, staging);
            if (!identity.id().equals(extracted.id())
                    || !identity.version().equals(extracted.version())) {
                throw new IOException("Spin identity changed between manifest inspection and extraction");
            }
            if (Files.exists(release)) {
                SpinArchive.verifyDirectory(release);
                SpinArchive.deleteTree(staging);
            } else {
                SpinArchive.moveAtomic(staging, release);
            }
        } catch (IOException | RuntimeException failure) {
            SpinArchive.deleteTree(staging);
            throw failure;
        }

        SpinDefinition installed = SpinDefinition.load(release);
        SpinArchive.verifyDirectory(release);
        Current previousCurrent = Files.isRegularFile(componentRoot.resolve(CURRENT_FILE),
                LinkOption.NOFOLLOW_LINKS)
                ? current(home, identity.id()) : null;
        SpinDefinition previous = previousCurrent == null ? null : previousCurrent.definition();
        try {
            SpinWorkspace.Prepared workspace = SpinWorkspace.prepareForInstall(installed, home);
            // Publish the stable launchers first and switch the current pointer last.
            writeLaunchers(installed, home);
            if (previousCurrent != null && !releaseId.equals(previousCurrent.releaseId())) {
                writePointer(componentRoot, PREVIOUS_FILE, previousCurrent.releaseId());
            }
            writeCurrent(componentRoot, releaseId);
            return new Installed(installed, home, componentRoot, releaseId, release,
                    workspace.workspace(), identity.contentSha256(),
                    publisher == null ? null : publisher.publicKeySha256());
        } catch (IOException | RuntimeException failure) {
            if (previous != null) {
                try {
                    SpinWorkspace.prepareForInstall(previous, home);
                    writeLaunchers(previous, home);
                } catch (IOException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            throw failure;
        }
    }

    public static Current current(Path home) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        rejectSymlinkComponents(normalizedHome, "spin home");
        Path components = normalizedHome.resolve("components");
        rejectSymlinkComponents(components, "spin components directory");
        if (!Files.isDirectory(components, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("No spin is installed under " + normalizedHome);
        }
        try (var ids = Files.list(components)) {
            var installedIds = ids.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .toList();
            if (installedIds.size() != 1) {
                throw new IOException("Expected exactly one installed spin under " + normalizedHome
                        + ", found " + installedIds.size());
            }
            return current(normalizedHome, installedIds.get(0).getFileName().toString());
        }
    }

    public static Current current(Path home, String id) throws IOException {
        Path normalizedHome = home.toAbsolutePath().normalize();
        if (id == null || !id.matches("[a-z][a-z0-9-]{0,62}")) {
            throw new IOException("Invalid spin id: " + id);
        }
        Path componentRoot = normalizedHome.resolve("components").resolve(id).normalize();
        requireWithin(normalizedHome, componentRoot);
        rejectSymlinkComponents(componentRoot, "spin component directory");
        Path pointer = componentRoot.resolve(CURRENT_FILE);
        if (!Files.isRegularFile(pointer, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(pointer)) {
            throw new IOException("Installed spin has no valid current pointer: " + pointer);
        }
        String releaseId = Files.readString(pointer, StandardCharsets.UTF_8).trim();
        if (!releaseId.matches("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,160}")) {
            throw new IOException("Invalid current spin release id: " + releaseId);
        }
        Path release = componentRoot.resolve("releases").resolve(releaseId).normalize();
        requireWithin(componentRoot.resolve("releases"), release);
        SpinArchive.verifyDirectory(release);
        SpinDefinition definition = SpinDefinition.load(release);
        if (!id.equals(definition.id())) {
            throw new IOException("Current release id does not match installed component: "
                    + definition.id() + " != " + id);
        }
        return new Current(definition, normalizedHome, componentRoot, releaseId, release,
                normalizedHome.resolve("workspace"));
    }

    public static Path defaultHome(String id) {
        return ai.kompile.cli.common.KompileHome.userHomeDirectory().resolve("." + id)
                .toAbsolutePath().normalize();
    }

    /** List all installed releases inside a single spin home. */
    public static List<ReleaseInfo> listReleases(Path home) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        rejectSymlinkComponents(normalizedHome, "spin home");
        Path componentRoot = resolveSingleComponentRoot(normalizedHome);
        String id = componentRoot.getFileName().toString();
        String activeId = readPointerIfPresent(componentRoot, CURRENT_FILE);
        String previousId = readPointerIfPresent(componentRoot, PREVIOUS_FILE);
        Path releasesDir = componentRoot.resolve("releases");
        List<ReleaseInfo> result = new ArrayList<>();
        if (!Files.isDirectory(releasesDir, LinkOption.NOFOLLOW_LINKS)) {
            return result;
        }
        try (var stream = Files.list(releasesDir)) {
            List<Path> dirs = stream
                    .filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path dir : dirs) {
                String relId = dir.getFileName().toString();
                String version = relId;
                String displayName = id;
                boolean valid = true;
                String error = null;
                try {
                    SpinDefinition def = SpinDefinition.load(dir);
                    version = def.version();
                    displayName = def.displayName();
                } catch (Exception e) {
                    valid = false;
                    error = e.getMessage();
                }
                result.add(new ReleaseInfo(
                        id, displayName, relId, version, dir,
                        relId.equals(activeId), relId.equals(previousId), valid, error));
            }
        }
        return result;
    }

    /** Discover installed spin homes under a base directory (typically user home). */
    public static List<InstalledSpinSummary> listInstalledHomes(Path baseDir) throws IOException {
        Path root = baseDir == null
                ? ai.kompile.cli.common.KompileHome.userHomeDirectory().toAbsolutePath().normalize()
                : baseDir.toAbsolutePath().normalize();
        List<InstalledSpinSummary> found = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return found;
        try (var entries = Files.list(root)) {
            List<Path> candidates = entries
                    .filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path candidate : candidates) {
                Path components = candidate.resolve("components");
                if (!Files.isDirectory(components, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    Current cur = current(candidate);
                    List<ReleaseInfo> releases = listReleases(candidate);
                    String prev = readPointerIfPresent(cur.componentRoot(), PREVIOUS_FILE);
                    found.add(new InstalledSpinSummary(
                            cur.definition().id(), cur.definition().displayName(),
                            cur.definition().version(), cur.releaseId(), prev,
                            candidate, releases.size(), true, null));
                } catch (Exception ignored) {
                    // Skip non-spin dotdirs (like ~/.kompile itself) or incomplete folders.
                }
            }
        }
        return found;
    }

    /** Atomically roll back an installed spin to its previous or a named release. */
    public static Current rollback(Path home, String requestedReleaseId) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        rejectSymlinkComponents(normalizedHome, "spin home");
        Path installLock = normalizedHome.resolve(".spin-install.lock");
        rejectSymlinkComponents(installLock, "spin install lock");
        try (FileChannel channel = FileChannel.open(installLock,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            Current active = current(normalizedHome);
            Path componentRoot = active.componentRoot();
            String targetReleaseId = (requestedReleaseId == null || requestedReleaseId.isBlank())
                    ? readPointerIfPresent(componentRoot, PREVIOUS_FILE)
                    : requestedReleaseId.trim();
            if (targetReleaseId == null || targetReleaseId.isBlank()) {
                throw new IOException("No previous release recorded for rollback under " + normalizedHome);
            }
            if (!targetReleaseId.matches("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,160}")) {
                throw new IOException("Invalid target spin release id: " + targetReleaseId);
            }
            if (targetReleaseId.equals(active.releaseId())) {
                throw new IOException("Release is already active: " + targetReleaseId);
            }
            Path releasesDir = componentRoot.resolve("releases");
            Path targetRelease = releasesDir.resolve(targetReleaseId).normalize();
            requireWithin(releasesDir, targetRelease);
            if (!Files.isDirectory(targetRelease, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Target release does not exist: " + targetReleaseId);
            }
            SpinArchive.verifyDirectory(targetRelease);
            SpinDefinition targetDef = SpinDefinition.load(targetRelease);
            if (!active.definition().id().equals(targetDef.id())) {
                throw new IOException("Target release spin id mismatch: " + targetDef.id());
            }
            try {
                SpinWorkspace.prepareForInstall(targetDef, normalizedHome);
                writeLaunchers(targetDef, normalizedHome);
                writePointer(componentRoot, PREVIOUS_FILE, active.releaseId());
                writeCurrent(componentRoot, targetReleaseId);
                return new Current(targetDef, normalizedHome, componentRoot,
                        targetReleaseId, targetRelease, normalizedHome.resolve("workspace"));
            } catch (IOException | RuntimeException failure) {
                try {
                    SpinWorkspace.prepareForInstall(active.definition(), normalizedHome);
                    writeLaunchers(active.definition(), normalizedHome);
                } catch (IOException restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
                throw failure;
            }
        }
    }

    /** Uninstall a spin cleanly, preserving user workspace unless {@code purgeWorkspace} is true. */
    public static UninstallResult uninstall(Path home, boolean purgeWorkspace) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        rejectSymlinkComponents(normalizedHome, "spin home");
        if (!Files.isDirectory(normalizedHome, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Spin home does not exist: " + normalizedHome);
        }
        String spinId = null;
        String activeRelease = null;
        Path installLock = normalizedHome.resolve(".spin-install.lock");
        rejectSymlinkComponents(installLock, "spin install lock");
        try (FileChannel channel = FileChannel.open(installLock,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            try {
                Current cur = current(normalizedHome);
                spinId = cur.definition().id();
                activeRelease = cur.releaseId();
            } catch (IOException ignoredMissing) {
                Path components = normalizedHome.resolve("components");
                if (Files.isDirectory(components, LinkOption.NOFOLLOW_LINKS)) {
                    try (var ids = Files.list(components)) {
                        spinId = ids.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                                .map(p -> p.getFileName().toString())
                                .findFirst().orElse(null);
                    }
                }
            }
            SpinArchive.deleteTree(normalizedHome.resolve("bin"));
            SpinArchive.deleteTree(normalizedHome.resolve("components"));
            SpinArchive.deleteTree(normalizedHome.resolve("receipts"));
            SpinArchive.deleteTree(normalizedHome.resolve("installation-assets"));
            if (purgeWorkspace) {
                SpinArchive.deleteTree(normalizedHome.resolve("logs"));
                SpinArchive.deleteTree(normalizedHome.resolve("workspace"));
            }
        }
        if (purgeWorkspace) {
            Files.deleteIfExists(installLock);
            try (var remaining = Files.list(normalizedHome)) {
                if (remaining.findAny().isEmpty()) {
                    Files.deleteIfExists(normalizedHome);
                }
            }
        }
        return new UninstallResult(spinId, activeRelease, normalizedHome, purgeWorkspace,
                Files.exists(normalizedHome.resolve("workspace")));
    }

    private static Path resolveSingleComponentRoot(Path normalizedHome) throws IOException {
        Path components = normalizedHome.resolve("components");
        rejectSymlinkComponents(components, "spin components directory");
        if (!Files.isDirectory(components, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("No spin is installed under " + normalizedHome);
        }
        try (var ids = Files.list(components)) {
            List<Path> installedIds = ids.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .toList();
            if (installedIds.size() != 1) {
                throw new IOException("Expected exactly one installed spin under " + normalizedHome
                        + ", found " + installedIds.size());
            }
            return installedIds.get(0);
        }
    }

    private static String readPointerIfPresent(Path componentRoot, String pointerName) throws IOException {
        Path pointer = componentRoot.resolve(pointerName);
        if (!Files.isRegularFile(pointer, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(pointer)) {
            return null;
        }
        String value = Files.readString(pointer, StandardCharsets.UTF_8).trim();
        return value.isEmpty() ? null : value;
    }

    private static void writeCurrent(Path componentRoot, String releaseId) throws IOException {
        writePointer(componentRoot, CURRENT_FILE, releaseId);
    }

    private static void writePointer(Path componentRoot, String pointerName, String releaseId) throws IOException {
        Files.createDirectories(componentRoot);
        Path pointer = componentRoot.resolve(pointerName);
        writeAtomic(pointer, releaseId + "\n");
    }

    private static void writeLaunchers(SpinDefinition definition, Path home) throws IOException {
        boolean nativeAgent = false;
        if (definition.projectBacked() && !"jar".equals(definition.project().distribution().getDelivery())) {
            try {
                SpinDefinition.requireNative(definition.root().resolve("runtime"), "kompile-agent");
                nativeAgent = true;
            } catch (IOException noNative) {
                if ("native".equals(definition.project().distribution().getDelivery())) throw noNative;
            }
        }
        Path bin = home.resolve("bin");
        rejectSymlinkComponents(bin, "spin launcher directory");
        Files.createDirectories(bin);
        Path unix = bin.resolve(definition.commandName());
        String script = """
                #!/usr/bin/env sh
                set -eu
                SPIN_HOME="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
                SPIN_ID="%s"
                IFS= read -r SPIN_RELEASE < "$SPIN_HOME/components/$SPIN_ID/current"
                EMBEDDED="$SPIN_HOME/components/$SPIN_ID/releases/$SPIN_RELEASE/runtime"

                if [ "%s" = "true" ]; then
                  export KOMPILE_INSTALL_DIR="$EMBEDDED" KOMPILE_DIST_HOME="$EMBEDDED"
                  unset KOMPILE_AGENT KOMPILE_CLI
                  if [ "%s" = "true" ] && [ -x "$EMBEDDED/bin/kompile-agent" ]; then
                    exec "$EMBEDDED/bin/kompile-agent" spin launch --home "$SPIN_HOME" "$@"
                  fi
                  if [ "%s" = "true" ]; then
                    echo "error: native spin requires its bundled native kompile-agent" >&2
                    exit 1
                  fi
                  if [ -f "$EMBEDDED/lib/kompile-agent.jar" ]; then
                    JAVA_BIN="${KOMPILE_JAVA:-java}"
                    [ ! -x "$EMBEDDED/runtime/bin/java" ] || JAVA_BIN="$EMBEDDED/runtime/bin/java"
                    exec "$JAVA_BIN" "-Dkompile.dist.home=$EMBEDDED" "-Djava.library.path=$EMBEDDED/bin:$EMBEDDED/lib" "-Dspring.config.additional-location=optional:file:$EMBEDDED/conf/" -jar "$EMBEDDED/lib/kompile-agent.jar" spin launch --home "$SPIN_HOME" "$@"
                  fi
                  echo "error: bundled kompile-agent is required; global fallback is disabled" >&2
                  exit 1
                fi

                if [ -n "${KOMPILE_AGENT:-}" ] && [ -x "$KOMPILE_AGENT" ]; then
                  exec "$KOMPILE_AGENT" spin launch --home "$SPIN_HOME" "$@"
                fi
                if [ -x "$EMBEDDED/bin/kompile-agent" ]; then
                  exec "$EMBEDDED/bin/kompile-agent" spin launch --home "$SPIN_HOME" "$@"
                fi
                if command -v kompile-agent >/dev/null 2>&1; then
                  exec kompile-agent spin launch --home "$SPIN_HOME" "$@"
                fi
                KOMPILE_ROOT="${KOMPILE_INSTALL_DIR:-$HOME/.kompile}"
                if [ -x "$KOMPILE_ROOT/bin/kompile-agent" ]; then
                  exec "$KOMPILE_ROOT/bin/kompile-agent" spin launch --home "$SPIN_HOME" "$@"
                fi

                AGENT_JAR=""
                [ -f "$EMBEDDED/lib/kompile-agent.jar" ] && AGENT_JAR="$EMBEDDED/lib/kompile-agent.jar"
                [ -z "$AGENT_JAR" ] && [ -f "$KOMPILE_ROOT/lib/kompile-agent.jar" ] && AGENT_JAR="$KOMPILE_ROOT/lib/kompile-agent.jar"
                if [ -n "$AGENT_JAR" ]; then
                  JAVA_BIN="${KOMPILE_JAVA:-}"
                  [ -z "$JAVA_BIN" ] && [ -x "$EMBEDDED/runtime/bin/java" ] && JAVA_BIN="$EMBEDDED/runtime/bin/java"
                  [ -z "$JAVA_BIN" ] && [ -x "$KOMPILE_ROOT/runtime/bin/java" ] && JAVA_BIN="$KOMPILE_ROOT/runtime/bin/java"
                  [ -z "$JAVA_BIN" ] && JAVA_BIN="java"
                  exec "$JAVA_BIN" -jar "$AGENT_JAR" spin launch --home "$SPIN_HOME" "$@"
                fi
                echo "error: kompile-agent is required to launch $SPIN_ID" >&2
                exit 1
                """.formatted(definition.id(), definition.projectBacked(),
                        nativeAgent, definition.projectBacked() && "native".equals(definition.project().distribution().getDelivery()));
        writeAtomic(unix, script);
        if (!isWindows() && !unix.toFile().setExecutable(true, false)
                && !Files.isExecutable(unix)) {
            throw new IOException("Could not make spin launcher executable: " + unix);
        }

        Path windows = bin.resolve(definition.commandName() + ".cmd");
        String cmd = """
                @echo off
                setlocal
                set "SPIN_HOME=%%~dp0.."
                set "SPIN_ID=%s"
                set /p SPIN_RELEASE=<"%%SPIN_HOME%%\\components\\%%SPIN_ID%%\\current"
                set "EMBEDDED=%%SPIN_HOME%%\\components\\%%SPIN_ID%%\\releases\\%%SPIN_RELEASE%%\\runtime"
                if "%s"=="true" goto curated
                if not "%%KOMPILE_AGENT%%"=="" goto explicit
                if exist "%%EMBEDDED%%\\bin\\kompile-agent.exe" (
                  "%%EMBEDDED%%\\bin\\kompile-agent.exe" spin launch --home "%%SPIN_HOME%%" %%*
                  exit /b %%ERRORLEVEL%%
                )
                where kompile-agent.exe >nul 2>nul && (
                  kompile-agent.exe spin launch --home "%%SPIN_HOME%%" %%*
                  exit /b %%ERRORLEVEL%%
                )
                set "KROOT=%%KOMPILE_INSTALL_DIR%%"
                if "%%KROOT%%"=="" set "KROOT=%%USERPROFILE%%\\.kompile"
                if exist "%%KROOT%%\\bin\\kompile-agent.exe" (
                  "%%KROOT%%\\bin\\kompile-agent.exe" spin launch --home "%%SPIN_HOME%%" %%*
                  exit /b %%ERRORLEVEL%%
                )
                set "AGENT_JAR="
                if exist "%%EMBEDDED%%\\lib\\kompile-agent.jar" set "AGENT_JAR=%%EMBEDDED%%\\lib\\kompile-agent.jar"
                if "%%AGENT_JAR%%"=="" if exist "%%KROOT%%\\lib\\kompile-agent.jar" set "AGENT_JAR=%%KROOT%%\\lib\\kompile-agent.jar"
                if not "%%AGENT_JAR%%"=="" goto jar
                echo error: kompile-agent is required to launch %%SPIN_ID%% 1>&2
                exit /b 1
                :jar
                set "JAVA_BIN=%%KOMPILE_JAVA%%"
                if "%%JAVA_BIN%%"=="" if exist "%%EMBEDDED%%\\runtime\\bin\\java.exe" set "JAVA_BIN=%%EMBEDDED%%\\runtime\\bin\\java.exe"
                if "%%JAVA_BIN%%"=="" if exist "%%KROOT%%\\runtime\\bin\\java.exe" set "JAVA_BIN=%%KROOT%%\\runtime\\bin\\java.exe"
                if "%%JAVA_BIN%%"=="" set "JAVA_BIN=java"
                "%%JAVA_BIN%%" -jar "%%AGENT_JAR%%" spin launch --home "%%SPIN_HOME%%" %%*
                exit /b %%ERRORLEVEL%%
                :explicit
                "%%KOMPILE_AGENT%%" spin launch --home "%%SPIN_HOME%%" %%*
                exit /b %%ERRORLEVEL%%
                :curated
                set "KOMPILE_INSTALL_DIR=%%EMBEDDED%%"
                set "KOMPILE_DIST_HOME=%%EMBEDDED%%"
                set "KOMPILE_AGENT="
                set "KOMPILE_CLI="
                if "%s"=="true" if exist "%%EMBEDDED%%\\bin\\kompile-agent.exe" (
                  "%%EMBEDDED%%\\bin\\kompile-agent.exe" spin launch --home "%%SPIN_HOME%%" %%*
                  exit /b %%ERRORLEVEL%%
                )
                if "%s"=="true" (
                  echo error: native spin requires its bundled native kompile-agent 1>&2
                  exit /b 1
                )
                if not exist "%%EMBEDDED%%\\lib\\kompile-agent.jar" (
                  echo error: bundled kompile-agent is required; global fallback is disabled 1>&2
                  exit /b 1
                )
                set "JAVA_BIN=%%KOMPILE_JAVA%%"
                if "%%JAVA_BIN%%"=="" set "JAVA_BIN=java"
                if exist "%%EMBEDDED%%\\runtime\\bin\\java.exe" set "JAVA_BIN=%%EMBEDDED%%\\runtime\\bin\\java.exe"
                "%%JAVA_BIN%%" "-Dkompile.dist.home=%%EMBEDDED%%" "-Djava.library.path=%%EMBEDDED%%\\bin;%%EMBEDDED%%\\lib" "-Dspring.config.additional-location=optional:file:%%EMBEDDED%%\\conf/" -jar "%%EMBEDDED%%\\lib\\kompile-agent.jar" spin launch --home "%%SPIN_HOME%%" %%*
                exit /b %%ERRORLEVEL%%
                """.formatted(definition.id(), definition.projectBacked(),
                        nativeAgent, definition.projectBacked() && "native".equals(definition.project().distribution().getDelivery()));
        writeAtomic(windows, cmd);
    }

    private static void writeAtomic(Path target, String content) throws IOException {
        rejectSymlinkComponents(target, "managed spin install file");
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling("." + target.getFileName()
                + ".tmp-" + UUID.randomUUID());
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "")
                .toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private static void rejectSymlinkComponents(Path path, String label) throws IOException {
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(path, label + " contains a symbolic link");
    }

    private static void requireWithin(Path root, Path target) throws IOException {
        if (!target.startsWith(root)) throw new IOException("Install path escapes spin root: " + target);
    }

    public record Installed(SpinDefinition definition, Path home, Path componentRoot,
                            String releaseId, Path release, Path workspace,
                            String contentSha256, String publisherKeySha256) { }

    public record Current(SpinDefinition definition, Path home, Path componentRoot,
                          String releaseId, Path release, Path workspace) { }

    public record ReleaseInfo(String spinId, String displayName, String releaseId, String version,
                              Path releasePath, boolean active, boolean previous,
                              boolean valid, String error) { }

    public record InstalledSpinSummary(String spinId, String displayName, String version,
                                       String activeReleaseId, String previousReleaseId,
                                       Path home, int releaseCount, boolean valid, String error) { }

    public record UninstallResult(String spinId, String previousReleaseId, Path home,
                                  boolean workspacePurged, boolean workspacePreserved) { }
}
