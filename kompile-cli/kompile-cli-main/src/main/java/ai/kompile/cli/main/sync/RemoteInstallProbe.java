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
package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight probe of a local or SSH target's canonical home, OS/architecture,
 * Java runtime, installed {@code kompile} launcher, {@code .dist-info.json}, and
 * GPU/accelerator backend capability.
 */
public record RemoteInstallProbe(
        String realHome,
        String kompileHome,
        String platform,
        String javaVersion,
        boolean kompileInstalled,
        String kompileBinary,
        boolean hasRsync,
        String detectedBackend,
        String installedBackend,
        String installedVariant,
        String installedVersion) {

    public boolean emptyInstall() {
        return !kompileInstalled && (installedBackend == null || installedBackend.isBlank());
    }

    /** Prefers the installed backend profile from .dist-info.json, falling back to hardware detection. */
    public String effectiveBackend() {
        if (hasInstalledBackend()) {
            return installedBackend;
        }
        return (detectedBackend == null || detectedBackend.isBlank()) ? "cpu" : detectedBackend;
    }

    /** True when the install's metadata records a backend lane. */
    public boolean hasInstalledBackend() {
        return installedBackend != null && !installedBackend.isBlank() && !"none".equalsIgnoreCase(installedBackend);
    }

    /**
     * CUDA line assumed for an NVIDIA host before a release is consulted: linux-arm64 is built
     * for CUDA 13.1 only. A release install refines this in install.sh, which checks the driver
     * and the lanes the release publishes.
     */
    static String defaultCudaProfile(String platform) {
        return "linux-arm64".equals(platform) ? "cuda-13.1" : "cuda-12.9";
    }

    /** Probes a local Kompile install root without spawning SSH. */
    public static RemoteInstallProbe probeLocal(Path kompileHome) {
        Path resolvedHome = ai.kompile.cli.common.SafePaths.resolveTrustedPrefix(kompileHome);
        Path userHome = ai.kompile.cli.common.KompileHome.userHomeDirectory();
        Path launcher = resolvedHome.resolve("bin").resolve("kompile");
        boolean installed = Files.isRegularFile(launcher) && Files.isExecutable(launcher);
        String binary = installed ? launcher.toString() : null;

        String installedBackend = "";
        String installedVariant = "";
        String installedVersion = "";
        Path distInfo = resolvedHome.resolve(".dist-info.json");
        if (Files.isRegularFile(distInfo)) {
            try {
                JsonNode json = SyncProtocol.mapper().readTree(distInfo.toFile());
                installedBackend = json.path("backendProfile").asText("");
                installedVariant = json.path("variant").asText("");
                installedVersion = json.path("version").asText("");
            } catch (IOException ignored) {
                // Corrupt or unreadable metadata is treated as absent.
            }
        }
        if (installedBackend == null || installedBackend.isBlank() || "none".equalsIgnoreCase(installedBackend)) {
            Path runtimeInfo = resolvedHome.resolve(".local-runtime-info.json");
            if (Files.isRegularFile(runtimeInfo)) {
                try {
                    JsonNode rtJson = SyncProtocol.mapper().readTree(runtimeInfo.toFile());
                    String rtBackend = rtJson.path("backendProfile").asText("");
                    if (!rtBackend.isBlank() && !"none".equalsIgnoreCase(rtBackend)) {
                        installedBackend = rtBackend;
                    }
                } catch (IOException ignored) {
                    // Corrupt or unreadable metadata is treated as absent.
                }
            }
        }
        String detected = detectLocalHardwareBackend();
        if (installedBackend != null && !installedBackend.isBlank()
                && !"none".equalsIgnoreCase(installedBackend)
                && "cpu".equals(detected)) {
            detected = installedBackend;
        }
        return new RemoteInstallProbe(
                userHome.toString(),
                resolvedHome.toString(),
                currentPlatform(),
                System.getProperty("java.version", ""),
                installed,
                binary,
                commandAvailable("rsync"),
                detected,
                installedBackend,
                installedVariant,
                installedVersion);
    }

    /** Fast non-blocking hardware accelerator detection for the local host. */
    public static String detectLocalHardwareBackend() {
        String override = System.getProperty("kompile.probe.detectedBackend");
        if (override != null && !override.isBlank()) {
            return override.trim();
        }
        String osLower = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osLower.contains("win")) {
            if (commandAvailable("nvidia-smi.exe") || commandAvailable("nvidia-smi")) {
                return defaultCudaProfile(currentPlatform());
            }
            if (commandAvailable("vulkaninfo.exe") || commandAvailable("vulkaninfo")) {
                return "vulkan";
            }
            return "cpu";
        }
        if (Files.exists(Path.of("/dev/nvidiactl")) && commandAvailable("nvidia-smi")) {
            return defaultCudaProfile(currentPlatform());
        }
        if (Files.exists(Path.of("/dev/kfd")) || commandAvailable("rocm-smi")) {
            return "zluda";
        }
        if (Files.exists(Path.of("/dev/dri/renderD128")) || commandAvailable("vulkaninfo")) {
            return "vulkan";
        }
        return "cpu";
    }

    /** Runs a single non-interactive SSH probe against a remote host. */
    public static RemoteInstallProbe probeSsh(String sshTarget, int port, Path sshExecutable,
                                              String remoteHomeOverride) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(sshExecutable.toString());
        if (port > 0) {
            command.add("-p");
            command.add(String.valueOf(port));
        }
        command.add("-o");
        command.add("BatchMode=yes");
        command.add("-o");
        command.add("ConnectTimeout=15");
        command.add("--");
        command.add(sshTarget);
        command.add(buildRemoteProbeScript(remoteHomeOverride));

        Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
        try {
            byte[] stdout = process.getInputStream().readAllBytes();
            byte[] stderr = process.getErrorStream().readAllBytes();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("SSH probe timed out for " + sshTarget);
            }
            if (process.exitValue() != 0) {
                String err = new String(stderr, StandardCharsets.UTF_8).trim();
                throw new IOException("SSH probe failed for " + sshTarget + " (exit " + process.exitValue() + ")"
                        + (err.isEmpty() ? "" : ": " + err));
            }
            return parseProbeOutput(new String(stdout, StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("SSH probe interrupted for " + sshTarget, e);
        }
    }

    static String buildRemoteProbeScript(String remoteHomeOverride) {
        String homeExpr = (remoteHomeOverride != null && !remoteHomeOverride.isBlank())
                ? SyncTransport.shellQuote(remoteHomeOverride)
                : "\"${REAL_HOME}/.kompile\"";
        return "REAL_HOME=\"$(cd \"${HOME}\" 2>/dev/null && pwd -P || printf '%s' \"${HOME}\")\"; "
                + "KHOME=" + homeExpr + "; "
                + "case \"$KHOME\" in '~') KHOME=\"$REAL_HOME\";; '~/'*) KHOME=\"$REAL_HOME/${KHOME#~/}\";; esac; "
                + "printf 'REAL_HOME=%s\\n' \"$REAL_HOME\"; "
                + "printf 'KOMPILE_HOME=%s\\n' \"$KHOME\"; "
                + "printf 'OS=%s\\n' \"$(uname -s 2>/dev/null || echo unknown)\"; "
                + "printf 'ARCH=%s\\n' \"$(uname -m 2>/dev/null || echo unknown)\"; "
                + "if [ -x \"$KHOME/bin/kompile\" ]; then KBIN=\"$KHOME/bin/kompile\"; "
                + "elif command -v kompile >/dev/null 2>&1; then KBIN=\"$(command -v kompile)\"; else KBIN=\"\"; fi; "
                + "printf 'KOMPILE_BIN=%s\\n' \"$KBIN\"; "
                + "if command -v rsync >/dev/null 2>&1; then printf 'HAS_RSYNC=true\\n'; else printf 'HAS_RSYNC=false\\n'; fi; "
                + "JBIN=\"\"; "
                + "if [ -n \"${KOMPILE_JAVA:-}\" ] && [ -x \"$KOMPILE_JAVA\" ]; then JBIN=\"$KOMPILE_JAVA\"; "
                + "elif [ -n \"${JAVA_HOME:-}\" ] && [ -x \"$JAVA_HOME/bin/java\" ]; then JBIN=\"$JAVA_HOME/bin/java\"; "
                + "elif command -v java >/dev/null 2>&1; then JBIN=\"$(command -v java)\"; "
                + "elif [ -x \"$KHOME/runtime/bin/java\" ]; then JBIN=\"$KHOME/runtime/bin/java\"; fi; "
                + "if [ -n \"$JBIN\" ]; then JVER=\"$($JBIN -version 2>&1 | head -n 1)\"; else JVER=\"\"; fi; "
                + "printf 'JAVA_VERSION=%s\\n' \"$JVER\"; "
                + "if command -v nvidia-smi >/dev/null 2>&1 && nvidia-smi -L >/dev/null 2>&1; then "
                + "case \"$(uname -s 2>/dev/null)-$(uname -m 2>/dev/null)\" in "
                + "Linux-aarch64|Linux-arm64) BACKEND=" + defaultCudaProfile("linux-arm64") + ";; "
                + "*) BACKEND=" + defaultCudaProfile("linux-x86_64") + ";; esac; "
                + "elif [ -e /dev/kfd ] || command -v rocm-smi >/dev/null 2>&1; then BACKEND=zluda; "
                + "elif command -v vulkaninfo >/dev/null 2>&1 || [ -e /dev/dri/renderD128 ]; then BACKEND=vulkan; "
                + "else BACKEND=cpu; fi; "
                + "printf 'DETECTED_BACKEND=%s\\n' \"$BACKEND\"; "
                + "if [ -f \"$KHOME/.dist-info.json\" ]; then "
                + "printf 'DIST_BACKEND=%s\\n' \"$(sed -n 's/.*\"backendProfile\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p' \"$KHOME/.dist-info.json\" | head -n 1)\"; "
                + "printf 'DIST_VARIANT=%s\\n' \"$(sed -n 's/.*\"variant\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p' \"$KHOME/.dist-info.json\" | head -n 1)\"; "
                + "printf 'DIST_VERSION=%s\\n' \"$(sed -n 's/.*\"version\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p' \"$KHOME/.dist-info.json\" | head -n 1)\"; "
                + "fi";
    }

    /** Parses the key=value output produced by {@link #buildRemoteProbeScript(String)}. */
    static RemoteInstallProbe parseProbeOutput(String output) {
        Map<String, String> values = new LinkedHashMap<>();
        if (output != null) {
            for (String line : output.split("\\r?\\n")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    values.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            }
        }
        String realHome = values.getOrDefault("REAL_HOME", "");
        String kompileHome = values.getOrDefault("KOMPILE_HOME",
                realHome.isEmpty() ? "" : realHome + "/.kompile");
        String platform = normalizePlatform(values.getOrDefault("OS", ""), values.getOrDefault("ARCH", ""));
        String javaVersion = values.getOrDefault("JAVA_VERSION", "");
        String kompileBin = values.getOrDefault("KOMPILE_BIN", "");
        boolean hasRsync = "true".equalsIgnoreCase(values.getOrDefault("HAS_RSYNC", "false"));
        String detectedBackend = values.getOrDefault("DETECTED_BACKEND", "cpu");
        String distBackend = values.getOrDefault("DIST_BACKEND", "");
        String distVariant = values.getOrDefault("DIST_VARIANT", "");
        String distVersion = values.getOrDefault("DIST_VERSION", "");
        return new RemoteInstallProbe(
                realHome,
                kompileHome,
                platform,
                javaVersion,
                !kompileBin.isBlank(),
                kompileBin.isBlank() ? null : kompileBin,
                hasRsync,
                detectedBackend.isBlank() ? "cpu" : detectedBackend,
                distBackend,
                distVariant,
                distVersion);
    }

    public static String currentPlatform() {
        return normalizePlatform(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    static String normalizePlatform(String rawOs, String rawArch) {
        String osLower = rawOs == null ? "" : rawOs.toLowerCase(Locale.ROOT);
        String os;
        if (osLower.contains("linux")) os = "linux";
        else if (osLower.contains("darwin") || osLower.contains("mac")) os = "macosx";
        else if (osLower.contains("win")) os = "windows";
        else os = osLower.isBlank() ? "unknown" : osLower;

        String archLower = rawArch == null ? "" : rawArch.toLowerCase(Locale.ROOT);
        String arch;
        if (archLower.equals("x86_64") || archLower.equals("amd64")) arch = "x86_64";
        else if (archLower.equals("aarch64") || archLower.equals("arm64")) arch = "arm64";
        else arch = archLower.isBlank() ? "unknown" : archLower;

        return os + "-" + arch;
    }

    static boolean commandAvailable(String binary) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return false;
        for (String dir : pathEnv.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            if (dir.isBlank()) continue;
            Path candidate = Path.of(dir, binary);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return true;
            }
        }
        return false;
    }
}
