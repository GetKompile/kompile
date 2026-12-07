/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import ai.kompile.utils.HashUtils;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

/**
 * Generates zero-prerequisite self-extracting end-user installers ({@code .sh} for Linux/macOS,
 * {@code .ps1} for Windows) wrapping a verified {@code .kspin} archive and optional detached
 * publisher signature + trusted public key.
 */
public final class SpinInstallerBuilder {
    private static final int STREAM_CHUNK_BYTES = 57 * 1024; // exact multiple of 3 for streaming Base64

    private SpinInstallerBuilder() { }

    /**
     * Build a standalone self-extracting installer for the given {@code .kspin} archive.
     *
     * @param archive          the built {@code .kspin} archive
     * @param output           destination installer file (e.g. {@code my-spin-1.0.0-install.sh} or {@code .ps1})
     * @param rawFormat        {@code "sh"} (Unix/macOS) or {@code "ps1"} (Windows); inferred from extension if null/blank
     * @param signature        optional detached signature file to embed
     * @param trustedPublicKey optional PEM publisher public key to embed (requires {@code signature} or default {@code .sig})
     */
    public static BuiltInstaller build(Path archive,
                                       Path output,
                                       String rawFormat,
                                       Path signature,
                                       Path trustedPublicKey) throws IOException {
        if (archive == null) throw new IOException("Spin archive is required");
        Path source = archive.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Spin archive is not a regular file: " + source);
        }
        SpinArchive.Identity identity = SpinArchive.readIdentity(source);
        String archiveSha256 = HashUtils.sha256Hex(source);

        String format = resolveFormat(rawFormat, output);
        Path target = output == null
                ? source.resolveSibling(identity.id() + "-" + identity.version()
                        + "-installer." + format)
                : output.toAbsolutePath().normalize();
        if (target.getParent() != null) Files.createDirectories(target.getParent());

        String pubKeyB64 = "";
        String sigB64 = "";
        if (trustedPublicKey != null) {
            Path keyPath = trustedPublicKey.toAbsolutePath().normalize();
            Path sigPath = signature == null
                    ? SpinSignature.defaultSignaturePath(source)
                    : signature.toAbsolutePath().normalize();
            // Fail-closed: verify signature right now before embedding it in an end-user installer.
            SpinSignature.verify(source, sigPath, keyPath);
            pubKeyB64 = Base64.getEncoder().encodeToString(Files.readAllBytes(keyPath));
            sigB64 = Base64.getEncoder().encodeToString(Files.readAllBytes(sigPath));
        } else if (signature != null) {
            throw new IOException("--signature requires --trusted-key");
        }

        Path temp = target.resolveSibling("." + target.getFileName() + ".tmp-" + UUID.randomUUID());
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp))) {
            String header = "ps1".equals(format)
                    ? powershellHeader(identity, archiveSha256, pubKeyB64, sigB64)
                    : posixHeader(identity, archiveSha256, pubKeyB64, sigB64);
            out.write(header.getBytes(StandardCharsets.UTF_8));
            streamBase64Lines(source, out);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(temp);
            throw failure;
        }
        SpinArchive.moveAtomic(temp, target);
        if ("sh".equals(format) && !isWindows()) {
            target.toFile().setExecutable(true, false);
        }
        return new BuiltInstaller(target, format, identity.id(), identity.version(),
                archiveSha256, HashUtils.sha256Hex(target), Files.size(target),
                !pubKeyB64.isEmpty());
    }

    private static String resolveFormat(String rawFormat, Path output) throws IOException {
        if (rawFormat != null && !rawFormat.isBlank()) {
            String clean = rawFormat.trim().toLowerCase(Locale.ROOT);
            if ("sh".equals(clean) || "unix".equals(clean) || "posix".equals(clean)) return "sh";
            if ("ps1".equals(clean) || "powershell".equals(clean) || "windows".equals(clean)) return "ps1";
            throw new IOException("Unsupported installer format '" + rawFormat + "' (expected sh or ps1)");
        }
        if (output != null && output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".ps1")) {
            return "ps1";
        }
        return "sh";
    }

    private static void streamBase64Lines(Path source, OutputStream out) throws IOException {
        Base64.Encoder encoder = Base64.getMimeEncoder(76, new byte[]{'\n'});
        byte[] buffer = new byte[STREAM_CHUNK_BYTES];
        try (InputStream in = new BufferedInputStream(Files.newInputStream(source))) {
            int offset = 0;
            while (true) {
                int read = in.read(buffer, offset, buffer.length - offset);
                if (read < 0) {
                    if (offset > 0) {
                        byte[] tail = new byte[offset];
                        System.arraycopy(buffer, 0, tail, 0, offset);
                        out.write(encoder.encode(tail));
                        out.write('\n');
                    }
                    break;
                }
                offset += read;
                if (offset == buffer.length) {
                    out.write(encoder.encode(buffer));
                    out.write('\n');
                    offset = 0;
                }
            }
        }
    }

    private static String posixHeader(SpinArchive.Identity identity,
                                      String expectedSha256,
                                      String pubKeyB64,
                                      String sigB64) {
        return """
                #!/usr/bin/env sh
                set -eu

                SPIN_ID='%s'
                SPIN_VERSION='%s'
                EXPECTED_SHA256='%s'
                TRUSTED_PUBKEY_B64='%s'
                SIGNATURE_B64='%s'
                SPIN_HOME=""
                VERIFY_ONLY="false"

                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --home)
                      [ "$#" -ge 2 ] || { echo "error: --home requires a directory" >&2; exit 2; }
                      SPIN_HOME="$2"
                      shift 2
                      ;;
                    --verify-only)
                      VERIFY_ONLY="true"
                      shift
                      ;;
                    -h|--help)
                      echo "Usage: $0 [--home <dir>] [--verify-only]"
                      echo "Installs Kompile spin $SPIN_ID ($SPIN_VERSION)."
                      exit 0
                      ;;
                    *)
                      echo "error: unknown option: $1" >&2
                      exit 2
                      ;;
                  esac
                done

                decode_b64() {
                  if base64 --help >/dev/null 2>&1; then
                    base64 -d
                  else
                    base64 -D
                  fi
                }

                sha256_file() {
                  if command -v sha256sum >/dev/null 2>&1; then
                    sha256sum "$1" | awk '{print $1}'
                  elif command -v shasum >/dev/null 2>&1; then
                    shasum -a 256 "$1" | awk '{print $1}'
                  elif command -v openssl >/dev/null 2>&1; then
                    openssl dgst -sha256 "$1" | awk '{print $NF}'
                  else
                    echo "error: sha256sum, shasum, or openssl is required to verify the installer" >&2
                    exit 1
                  fi
                }

                TMP_DIR="$(mktemp -d 2>/dev/null || mktemp -d -t kompile-spin-installer)"
                cleanup() {
                  rm -rf "$TMP_DIR"
                }
                trap cleanup EXIT HUP INT TERM

                ARCHIVE="$TMP_DIR/${SPIN_ID}-${SPIN_VERSION}.kspin"
                echo "Extracting $SPIN_ID ($SPIN_VERSION)..."
                awk '/^__KSPIN_ARCHIVE_BELOW__$/{found=1; next} found' "$0" | decode_b64 > "$ARCHIVE"

                ACTUAL_SHA256="$(sha256_file "$ARCHIVE")"
                if [ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]; then
                  echo "error: installer payload SHA-256 mismatch!" >&2
                  echo "  expected: $EXPECTED_SHA256" >&2
                  echo "  actual:   $ACTUAL_SHA256" >&2
                  exit 1
                fi
                echo "Verified archive SHA-256: $ACTUAL_SHA256"

                if [ "$VERIFY_ONLY" = "true" ]; then
                  exit 0
                fi

                TRUST_ARGS=""
                if [ -n "$TRUSTED_PUBKEY_B64" ] && [ -n "$SIGNATURE_B64" ]; then
                  printf '%%s' "$TRUSTED_PUBKEY_B64" | decode_b64 > "$TMP_DIR/trusted.pub.pem"
                  printf '%%s' "$SIGNATURE_B64" | decode_b64 > "$TMP_DIR/archive.kspin.sig"
                  TRUST_ARGS="yes"
                fi

                BOOTSTRAP="$TMP_DIR/bootstrap"
                mkdir -p "$BOOTSTRAP"
                if command -v unzip >/dev/null 2>&1; then
                  unzip -q -o "$ARCHIVE" 'runtime/*' -d "$BOOTSTRAP" 2>/dev/null || true
                elif command -v jar >/dev/null 2>&1; then
                  (cd "$BOOTSTRAP" && jar xf "$ARCHIVE" runtime 2>/dev/null || true)
                fi

                run_install() {
                  if [ -n "$SPIN_HOME" ] && [ -n "$TRUST_ARGS" ]; then
                    "$@" spin install "$ARCHIVE" --home "$SPIN_HOME" --trusted-key "$TMP_DIR/trusted.pub.pem" --signature "$TMP_DIR/archive.kspin.sig"
                  elif [ -n "$SPIN_HOME" ]; then
                    "$@" spin install "$ARCHIVE" --home "$SPIN_HOME"
                  elif [ -n "$TRUST_ARGS" ]; then
                    "$@" spin install "$ARCHIVE" --trusted-key "$TMP_DIR/trusted.pub.pem" --signature "$TMP_DIR/archive.kspin.sig"
                  else
                    "$@" spin install "$ARCHIVE"
                  fi
                }

                if [ -x "$BOOTSTRAP/runtime/bin/kompile-agent" ]; then
                  run_install "$BOOTSTRAP/runtime/bin/kompile-agent"
                  exit 0
                fi
                if [ -f "$BOOTSTRAP/runtime/lib/kompile-agent.jar" ]; then
                  JAVA_BIN="${KOMPILE_JAVA:-java}"
                  [ ! -x "$BOOTSTRAP/runtime/runtime/bin/java" ] || JAVA_BIN="$BOOTSTRAP/runtime/runtime/bin/java"
                  run_install "$JAVA_BIN" -jar "$BOOTSTRAP/runtime/lib/kompile-agent.jar"
                  exit 0
                fi
                if command -v kompile-agent >/dev/null 2>&1; then
                  run_install kompile-agent
                  exit 0
                fi
                KOMPILE_ROOT="${KOMPILE_INSTALL_DIR:-$HOME/.kompile}"
                if [ -x "$KOMPILE_ROOT/bin/kompile-agent" ]; then
                  run_install "$KOMPILE_ROOT/bin/kompile-agent"
                  exit 0
                fi
                if [ -f "$KOMPILE_ROOT/lib/kompile-agent.jar" ]; then
                  JAVA_BIN="${KOMPILE_JAVA:-java}"
                  [ ! -x "$KOMPILE_ROOT/runtime/bin/java" ] || JAVA_BIN="$KOMPILE_ROOT/runtime/bin/java"
                  run_install "$JAVA_BIN" -jar "$KOMPILE_ROOT/lib/kompile-agent.jar"
                  exit 0
                fi
                echo "error: no embedded or installed kompile-agent found to install $SPIN_ID" >&2
                exit 1
                __KSPIN_ARCHIVE_BELOW__
                """.formatted(identity.id(), identity.version(), expectedSha256, pubKeyB64, sigB64);
    }

    private static String powershellHeader(SpinArchive.Identity identity,
                                           String expectedSha256,
                                           String pubKeyB64,
                                           String sigB64) {
        return """
                param(
                    [string]$HomeDir = "",
                    [switch]$VerifyOnly
                )
                $ErrorActionPreference = "Stop"

                $SpinId = '%s'
                $SpinVersion = '%s'
                $ExpectedSha256 = '%s'
                $TrustedPubKeyB64 = '%s'
                $SignatureB64 = '%s'

                $TmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("kompile-spin-installer-" + [System.Guid]::NewGuid().ToString("N"))
                New-Item -ItemType Directory -Path $TmpDir -Force | Out-Null
                try {
                    $ArchivePath = Join-Path $TmpDir "$SpinId-$SpinVersion.kspin"
                    Write-Host "Extracting $SpinId ($SpinVersion)..."
                    $markerFound = $false
                    $outStream = [System.IO.File]::Create($ArchivePath)
                    try {
                        foreach ($line in [System.IO.File]::ReadLines($PSCommandPath)) {
                            if (-not $markerFound) {
                                if ($line -eq '__KSPIN_ARCHIVE_BELOW__') { $markerFound = $true }
                                continue
                            }
                            if ([string]::IsNullOrWhiteSpace($line)) { continue }
                            $bytes = [System.Convert]::FromBase64String($line)
                            $outStream.Write($bytes, 0, $bytes.Length)
                        }
                    } finally {
                        $outStream.Dispose()
                    }

                    $actual = (Get-FileHash -Path $ArchivePath -Algorithm SHA256).Hash.ToLowerInvariant()
                    if ($actual -ne $ExpectedSha256) {
                        throw "Installer payload SHA-256 mismatch! expected=$ExpectedSha256 actual=$actual"
                    }
                    Write-Host "Verified archive SHA-256: $actual"
                    if ($VerifyOnly) { return }

                    $installArgs = @("spin", "install", $ArchivePath)
                    if ($HomeDir -ne "") {
                        $installArgs += @("--home", $HomeDir)
                    }
                    if ($TrustedPubKeyB64 -ne "" -and $SignatureB64 -ne "") {
                        $keyFile = Join-Path $TmpDir "trusted.pub.pem"
                        $sigFile = Join-Path $TmpDir "archive.kspin.sig"
                        [System.IO.File]::WriteAllBytes($keyFile, [System.Convert]::FromBase64String($TrustedPubKeyB64))
                        [System.IO.File]::WriteAllBytes($sigFile, [System.Convert]::FromBase64String($SignatureB64))
                        $installArgs += @("--trusted-key", $keyFile, "--signature", $sigFile)
                    }

                    Add-Type -AssemblyName System.IO.Compression.FileSystem
                    $bootstrap = Join-Path $TmpDir "bootstrap"
                    New-Item -ItemType Directory -Path $bootstrap -Force | Out-Null
                    $zip = [System.IO.Compression.ZipFile]::OpenRead($ArchivePath)
                    try {
                        foreach ($entry in $zip.Entries) {
                            if ($entry.FullName.StartsWith("runtime/") -and -not $entry.FullName.EndsWith("/")) {
                                $dest = Join-Path $bootstrap $entry.FullName
                                New-Item -ItemType Directory -Path (Split-Path $dest -Parent) -Force | Out-Null
                                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $dest, $true)
                            }
                        }
                    } finally {
                        $zip.Dispose()
                    }

                    $nativeAgent = Join-Path $bootstrap "runtime\\bin\\kompile-agent.exe"
                    $jarAgent = Join-Path $bootstrap "runtime\\lib\\kompile-agent.jar"
                    if (Test-Path $nativeAgent) {
                        & $nativeAgent @installArgs
                    } elseif (Test-Path $jarAgent) {
                        $java = Join-Path $bootstrap "runtime\\runtime\\bin\\java.exe"
                        if (-not (Test-Path $java)) { $java = "java" }
                        & $java -jar $jarAgent @installArgs
                    } elseif (Get-Command kompile-agent.exe -ErrorAction SilentlyContinue) {
                        & kompile-agent.exe @installArgs
                    } else {
                        throw "No embedded or installed kompile-agent found to install $SpinId"
                    }
                    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
                } finally {
                    Remove-Item -Path $TmpDir -Recurse -Force -ErrorAction SilentlyContinue
                }
                return
                __KSPIN_ARCHIVE_BELOW__
                """.formatted(identity.id(), identity.version(), expectedSha256, pubKeyB64, sigB64);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public record BuiltInstaller(Path installerPath, String format, String spinId, String version,
                                 String archiveSha256, String installerSha256, long bytes,
                                 boolean embeddedSignature) { }
}
