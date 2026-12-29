/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.web;

import ai.kompile.cli.common.util.JavaRuntimeLocator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Manages HTTPS certificates for Kompile's web apps ({@code kompile web --https}).
 *
 * <p>Prefers a real, publicly trusted Let's Encrypt certificate via {@code tailscale cert}
 * whenever Tailscale HTTPS certificates are enabled for the node. Otherwise maintains a
 * two-tier local PKI under {@code ~/.kompile/certs/}:
 * <ul>
 *   <li>A 10-year local Root CA ({@code kompile-root-ca.p12} private key + {@code kompile-root-ca.crt}
 *       public PEM with {@code BasicConstraints=CA:TRUE,pathlen:0} and {@code keyCertSign,cRLSign}).</li>
 *   <li>A CA-signed 365-day server leaf keystore ({@code kompile-web.p12}, strictly under the
 *       398-day Chrome/Safari maximum) carrying {@code serverAuth} EKU and SANs for
 *       {@code localhost}, loopback, local hostname, Tailscale DNS, and active LAN/Tailscale IPs.</li>
 * </ul>
 * Legacy bare self-signed keystores (chain length 1 or validity &gt; 398 days) and expired or
 * IP-stale leaf certificates are upgraded automatically.</p>
 */
public final class WebTlsKeystoreManager {

    public static final String CERTS_DIR_NAME = "certs";
    public static final String WEB_KEYSTORE_FILENAME = "kompile-web.p12";
    public static final String CUSTOM_WEB_KEYSTORE_FILENAME = "kompile-web-custom.p12";
    public static final String ROOT_CA_KEYSTORE_FILENAME = "kompile-root-ca.p12";
    public static final String ROOT_CA_CERT_FILENAME = "kompile-root-ca.crt";
    public static final String TAILSCALE_MARKER_FILENAME = "kompile-web.tailscale-dns";

    public static final String WEB_TLS_KEYSTORE_PASSWORD = "kompile-web-local";
    public static final String WEB_TLS_KEY_ALIAS = "kompile-web";
    public static final String ROOT_CA_ALIAS = "kompile-root-ca";
    public static final String ROOT_CA_COMMON_NAME = "Kompile Local Development CA";

    static final int ROOT_CA_VALIDITY_DAYS = 3650;
    static final int LEAF_VALIDITY_DAYS = 365;
    static final long MAX_BROWSER_LEAF_VALIDITY_DAYS = 397L;
    static final long RENEW_WITHIN_DAYS = 14L;
    private static final String EKU_SERVER_AUTH = "1.3.6.1.5.5.7.3.1";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WebTlsKeystoreManager() {
    }

    public enum TlsMode {
        ACME_LETS_ENCRYPT,
        TAILSCALE_LETS_ENCRYPT,
        CUSTOM_CERT,
        LOCAL_CA,
        LEGACY_SELF_SIGNED,
        NONE
    }

    public record WebTlsConfig(
            Path keystorePath,
            String password,
            String alias,
            String primaryHost,
            boolean tailscaleTrusted,
            TlsMode mode,
            Path caCertPath,
            String tailscaleHint) {
    }

    public record TailscaleProbe(
            String dnsName,
            boolean certDomainEnabled,
            String hint) {
    }

    public record TlsStatus(
            boolean tlsConfigured,
            TlsMode mode,
            boolean browserTrustedByDefault,
            boolean caCertAvailable,
            Path caCertPath,
            String caSubject,
            String caFingerprintSha256,
            String leafSubject,
            String leafIssuer,
            String leafNotBefore,
            String leafNotAfter,
            long leafValidityDays,
            boolean leafNeedsUpgrade,
            List<String> leafSans,
            String tailscaleDns,
            String tailscaleHint,
            Map<String, String> trustCommands) {
    }

    public record TrustInstallResult(
            boolean installedLocally,
            String summary,
            Path caCertPath,
            String caFingerprintSha256,
            Map<String, String> manualCommands) {
    }

    public static Path certsDir(Path homeDir) {
        return Objects.requireNonNull(homeDir, "homeDir")
                .resolve(CERTS_DIR_NAME)
                .toAbsolutePath()
                .normalize();
    }

    public static Path webKeystorePath(Path homeDir) {
        return certsDir(homeDir).resolve(WEB_KEYSTORE_FILENAME);
    }

    public static Path rootCaCertPath(Path homeDir) {
        return certsDir(homeDir).resolve(ROOT_CA_CERT_FILENAME);
    }

    /**
     * Builds an {@link SSLContext} that trusts the JVM default CA bundle plus Kompile's own
     * local Root CA ({@code kompile-root-ca.crt}) and web keystore ({@code kompile-web.p12})
     * when present. Never disables certificate verification for arbitrary remote hosts.
     * Returns {@code null} when neither local certificate file exists.
     */
    public static SSLContext createLocalWebSslContext(Path homeDir) {
        if (homeDir == null) {
            return null;
        }
        Path keystorePath = webKeystorePath(homeDir);
        Path rootCaPath = rootCaCertPath(homeDir);
        if (!Files.isRegularFile(keystorePath) && !Files.isRegularFile(rootCaPath)) {
            return null;
        }
        try {
            TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            defaultTmf.init((KeyStore) null);
            X509TrustManager defaultTm = findX509TrustManager(defaultTmf.getTrustManagers());

            KeyStore localKs = KeyStore.getInstance("PKCS12");
            if (Files.isRegularFile(keystorePath)) {
                try (InputStream in = Files.newInputStream(keystorePath)) {
                    localKs.load(in, WEB_TLS_KEYSTORE_PASSWORD.toCharArray());
                }
            } else {
                localKs.load(null, null);
            }
            if (Files.isRegularFile(rootCaPath)) {
                X509Certificate caCert = readPemCertificate(rootCaPath);
                if (caCert != null) {
                    localKs.setCertificateEntry("kompile-local-root-ca", caCert);
                }
            }
            TrustManagerFactory localTmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            localTmf.init(localKs);
            X509TrustManager localTm = findX509TrustManager(localTmf.getTrustManagers());
            if (defaultTm == null || localTm == null) {
                return null;
            }
            X509TrustManager composite = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    defaultTm.checkClientTrusted(chain, authType);
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    try {
                        defaultTm.checkServerTrusted(chain, authType);
                    } catch (CertificateException primaryFailure) {
                        localTm.checkServerTrusted(chain, authType);
                    }
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return defaultTm.getAcceptedIssuers();
                }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{composite}, null);
            return ctx;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static X509TrustManager findX509TrustManager(TrustManager[] managers) {
        if (managers == null) {
            return null;
        }
        for (TrustManager tm : managers) {
            if (tm instanceof X509TrustManager x509) {
                return x509;
            }
        }
        return null;
    }

    public static final String LOOPBACK_HTTP_PORT_PROPERTY = "kompile.web.loopback-http-port";
    public static final String HTTP_REDIRECT_PORT_PROPERTY = "kompile.web.http-redirect-port";
    public static final String HSTS_ENABLED_PROPERTY = "kompile.web.hsts-enabled";
    public static final String CANONICAL_HTTPS_HOST_PROPERTY = "kompile.web.canonical-https-host";
    public static final String AUTO_REDIRECT_HTTP_ON_TLS_PROPERTY = "kompile.web.auto-redirect-http-on-tls";
    public static final String COMPANION_HTTPS_PORT_PROPERTY = "kompile.web.https-port";
    public static final String COMPANION_HTTPS_KEYSTORE_PROPERTY = "kompile.web.ssl.key-store";
    public static final String COMPANION_HTTPS_PASSWORD_PROPERTY = "kompile.web.ssl.key-store-password";
    public static final String COMPANION_HTTPS_ALIAS_PROPERTY = "kompile.web.ssl.key-alias";
    public static final String COMPANION_HTTPS_REDIRECT_PROPERTY = "kompile.web.https-redirect-remote";

    /**
     * Returns the default loopback-only HTTP companion port for a given HTTPS port
     * (e.g., {@code 8081 -> 18081}), or {@code 0} if out of range.
     */
    public static int defaultLoopbackHttpPort(int httpsPort) {
        if (httpsPort <= 0) {
            return 0;
        }
        int candidate = httpsPort + 10_000;
        return candidate <= 65_535 ? candidate : 0;
    }

    /**
     * Returns the deterministic companion HTTPS port for a given HTTP port
     * ({@code 8081 -> 8443}, {@code 8082 -> 8444}, {@code 8085 -> 8447}, {@code 8080 -> 8442}),
     * ensuring zero port collisions across all Kompile web apps.
     */
    public static int defaultCompanionHttpsPort(int httpPort) {
        if (httpPort <= 0) {
            return 0;
        }
        int candidate = httpPort + 362;
        return candidate <= 65_535 ? candidate : 0;
    }

    public static List<String> buildCompanionHttpsAppArgs(WebTlsConfig tls, int httpsPort) {
        Objects.requireNonNull(tls, "tls");
        if (httpsPort <= 0 || httpsPort > 65_535) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        args.add("--" + COMPANION_HTTPS_PORT_PROPERTY + "=" + httpsPort);
        args.add("--" + COMPANION_HTTPS_KEYSTORE_PROPERTY + "=" + tls.keystorePath().toAbsolutePath());
        args.add("--" + COMPANION_HTTPS_PASSWORD_PROPERTY + "=" + tls.password());
        args.add("--" + COMPANION_HTTPS_ALIAS_PROPERTY + "=" + tls.alias());
        args.add("--" + COMPANION_HTTPS_REDIRECT_PROPERTY + "=true");
        if (isCanonicalPublicHost(tls)) {
            args.add("--" + CANONICAL_HTTPS_HOST_PROPERTY + "=" + tls.primaryHost().trim());
        }
        return List.copyOf(args);
    }

    public static List<String> buildTlsAppArgs(WebTlsConfig tls) {
        return buildTlsAppArgs(tls, 0);
    }

    public static List<String> buildTlsAppArgs(WebTlsConfig tls, int loopbackHttpPort) {
        Objects.requireNonNull(tls, "tls");
        List<String> args = new ArrayList<>();
        args.add("--server.ssl.enabled=true");
        args.add("--server.ssl.key-store=" + tls.keystorePath().toAbsolutePath());
        args.add("--server.ssl.key-store-type=PKCS12");
        args.add("--server.ssl.key-store-password=" + tls.password());
        args.add("--server.ssl.key-alias=" + tls.alias());
        if (loopbackHttpPort > 0 && loopbackHttpPort <= 65_535) {
            args.add("--" + LOOPBACK_HTTP_PORT_PROPERTY + "=" + loopbackHttpPort);
        }
        if (isCanonicalPublicHost(tls)) {
            args.add("--" + CANONICAL_HTTPS_HOST_PROPERTY + "=" + tls.primaryHost().trim());
        }
        return List.copyOf(args);
    }

    public static boolean isCanonicalPublicHost(WebTlsConfig tls) {
        if (tls == null || tls.primaryHost() == null || tls.primaryHost().isBlank()) {
            return false;
        }
        if (tls.mode() != TlsMode.ACME_LETS_ENCRYPT && tls.mode() != TlsMode.TAILSCALE_LETS_ENCRYPT) {
            return false;
        }
        String host = tls.primaryHost().trim();
        return host.contains(".") && !host.startsWith("*.") && !AutoRedirectHttp11NioProtocol.isNonLoopbackIpLiteral(host);
    }

    public static WebTlsConfig ensureWebTlsKeystore(Path homeDir, boolean allowTailscale) throws IOException {
        return ensureWebTlsKeystore(homeDir, allowTailscale, false);
    }

    /**
     * Converts a user-supplied PEM certificate (or fullchain) and PEM private key (for example from
     * Let's Encrypt, Caddy, corporate PKI, or {@code mkcert}) into a managed PKCS12 keystore under
     * {@code <homeDir>/certs/kompile-web-custom.p12}. Reuses the cached keystore while newer than
     * both source PEM files.
     */
    public static WebTlsConfig importCustomCertificate(Path homeDir, Path certPem, Path keyPem) throws IOException {
        Objects.requireNonNull(homeDir, "homeDir");
        Objects.requireNonNull(certPem, "certPem");
        Objects.requireNonNull(keyPem, "keyPem");
        Path absCert = certPem.toAbsolutePath().normalize();
        Path absKey = keyPem.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absCert)) {
            throw new IOException("TLS certificate PEM not found: " + absCert);
        }
        if (!Files.isRegularFile(absKey)) {
            throw new IOException("TLS private key PEM not found: " + absKey);
        }

        Path certsDir = certsDir(homeDir);
        Files.createDirectories(certsDir);
        restrictDirectoryPermissions(certsDir);

        Path customKeystore = certsDir.resolve(CUSTOM_WEB_KEYSTORE_FILENAME);
        boolean upToDate = Files.isRegularFile(customKeystore)
                && Files.size(customKeystore) > 0
                && Files.getLastModifiedTime(customKeystore).compareTo(Files.getLastModifiedTime(absCert)) >= 0
                && Files.getLastModifiedTime(customKeystore).compareTo(Files.getLastModifiedTime(absKey)) >= 0;

        if (!upToDate) {
            Path tmpP12 = certsDir.resolve(CUSTOM_WEB_KEYSTORE_FILENAME + ".tmp");
            Files.deleteIfExists(tmpP12);
            ProcessResult res = runProcess(
                    List.of(
                            "openssl", "pkcs12", "-export",
                            "-in", absCert.toString(),
                            "-inkey", absKey.toString(),
                            "-out", tmpP12.toString(),
                            "-name", WEB_TLS_KEY_ALIAS,
                            "-passout", "pass:" + WEB_TLS_KEYSTORE_PASSWORD),
                    15);
            if (res.exitCode() != 0 || !Files.isRegularFile(tmpP12)) {
                Files.deleteIfExists(tmpP12);
                throw new IOException("Failed to build PKCS12 keystore from --tls-cert/--tls-key via openssl: "
                        + summarizeProcessFailure(res));
            }
            Files.move(tmpP12, customKeystore, StandardCopyOption.REPLACE_EXISTING);
            restrictFilePermissions(customKeystore);
        }

        X509Certificate leaf = readPemCertificate(absCert);
        String primaryHost = resolvePrimaryHostFromCert(leaf);
        boolean publicCa = leaf != null && isIssuedByPublicCa(leaf);
        return new WebTlsConfig(
                customKeystore,
                WEB_TLS_KEYSTORE_PASSWORD,
                WEB_TLS_KEY_ALIAS,
                primaryHost,
                publicCa,
                TlsMode.CUSTOM_CERT,
                null,
                null);
    }

    private static String resolvePrimaryHostFromCert(X509Certificate cert) {
        if (cert != null) {
            for (String san : extractSanStrings(cert)) {
                if (san.startsWith("dns:")) {
                    String host = san.substring(4).trim();
                    if (!host.isBlank() && !"localhost".equalsIgnoreCase(host)) {
                        return host;
                    }
                }
            }
            String dn = cert.getSubjectX500Principal().getName();
            for (String part : dn.split(",")) {
                String trimmed = part.trim();
                if (trimmed.regionMatches(true, 0, "CN=", 0, 3)) {
                    String cn = trimmed.substring(3).trim();
                    if (!cn.isBlank()) {
                        return cn;
                    }
                }
            }
        }
        return resolveLocalHostName();
    }

    /**
     * Returns a real, publicly browser-trusted certificate (Let's Encrypt ACME DNS-01 or Tailscale
     * Let's Encrypt) when configured on this host, or {@code null} when only untrusted local certs
     * exist. Never generates or falls back to an untrusted Local Root CA.
     */
    public static WebTlsConfig findBrowserTrustedCert(Path homeDir, boolean allowTailscale) throws IOException {
        AcmeDns01CertificateManager.AcmeSavedConfig saved = AcmeDns01CertificateManager.loadSavedConfig(homeDir);
        WebTlsConfig acme = AcmeDns01CertificateManager.loadValidCachedAcmeCert(homeDir, null);
        if (acme != null) {
            if (saved != null && "direct".equalsIgnoreCase(saved.dnsProvider())) {
                String directHost = KompileDirectCertificateManager.loadSavedPrimaryHost(homeDir);
                if (directHost != null && !directHost.isBlank()) {
                    return new WebTlsConfig(
                            acme.keystorePath(),
                            acme.password(),
                            acme.alias(),
                            directHost,
                            acme.tailscaleTrusted(),
                            acme.mode(),
                            acme.caCertPath(),
                            acme.tailscaleHint());
                }
            }
            return acme;
        }
        if (saved != null) {
            try {
                if ("direct".equalsIgnoreCase(saved.dnsProvider())) {
                    return KompileDirectCertificateManager.ensureDirectCertificate(
                            homeDir,
                            new KompileDirectCertificateManager.DirectRequest(
                                    null,
                                    saved.email(),
                                    saved.staging(),
                                    saved.directoryUrl(),
                                    15,
                                    null),
                            false);
                }
                return AcmeDns01CertificateManager.ensureAcmeCertificate(
                        homeDir,
                        new AcmeDns01CertificateManager.AcmeRequest(
                                saved.domain(),
                                saved.email(),
                                saved.dnsProvider(),
                                null,
                                saved.dnsHookCommand(),
                                saved.staging(),
                                saved.directoryUrl(),
                                15),
                        false);
            } catch (IOException ignored) {
                // Fall through if renewal token is absent in this environment.
            }
        }
        if (allowTailscale) {
            Path certsDir = certsDir(homeDir);
            Path keystorePath = certsDir.resolve(WEB_KEYSTORE_FILENAME);
            Path tailscaleMarker = certsDir.resolve(TAILSCALE_MARKER_FILENAME);
            TailscaleProbe ts = probeTailscale();
            if (ts.dnsName() != null && ts.certDomainEnabled()) {
                Files.createDirectories(certsDir);
                restrictDirectoryPermissions(certsDir);
                boolean alreadyTailscale = Files.isRegularFile(keystorePath)
                        && Files.size(keystorePath) > 0
                        && Files.isRegularFile(tailscaleMarker)
                        && ts.dnsName().equalsIgnoreCase(Files.readString(tailscaleMarker, StandardCharsets.UTF_8).trim())
                        && !isLeafExpiringSoon(keystorePath);
                if (alreadyTailscale) {
                    return new WebTlsConfig(
                            keystorePath,
                            WEB_TLS_KEYSTORE_PASSWORD,
                            WEB_TLS_KEY_ALIAS,
                            ts.dnsName(),
                            true,
                            TlsMode.TAILSCALE_LETS_ENCRYPT,
                            null,
                            null);
                }
                if (tryGenerateTailscalePkcs12(certsDir, keystorePath, ts.dnsName()) == null) {
                    Files.writeString(tailscaleMarker, ts.dnsName() + "\n", StandardCharsets.UTF_8);
                    return new WebTlsConfig(
                            keystorePath,
                            WEB_TLS_KEYSTORE_PASSWORD,
                            WEB_TLS_KEY_ALIAS,
                            ts.dnsName(),
                            true,
                            TlsMode.TAILSCALE_LETS_ENCRYPT,
                            null,
                            null);
                }
            }
        }
        return null;
    }

    public static WebTlsConfig ensureWebTlsKeystore(
            Path homeDir, boolean allowTailscale, boolean forceRegenerate) throws IOException {
        Path certsDir = certsDir(homeDir);
        Files.createDirectories(certsDir);
        restrictDirectoryPermissions(certsDir);

        if (!forceRegenerate) {
            WebTlsConfig trusted = findBrowserTrustedCert(homeDir, allowTailscale);
            if (trusted != null) {
                return trusted;
            }
        }

        if (allowTailscale && !"false".equalsIgnoreCase(System.getenv("KOMPILE_DIRECT_AUTO"))) {
            try {
                return KompileDirectCertificateManager.ensureDirectCertificate(
                        homeDir,
                        new KompileDirectCertificateManager.DirectRequest(null, null, false, null, 15, null),
                        forceRegenerate);
            } catch (IOException ignored) {
                // Offline or broker unreachable: fall back to Tailscale/Local CA below.
            }
        }

        Path keystorePath = certsDir.resolve(WEB_KEYSTORE_FILENAME);
        Path tailscaleMarker = certsDir.resolve(TAILSCALE_MARKER_FILENAME);
        TailscaleProbe ts = allowTailscale ? probeTailscale() : new TailscaleProbe(null, false, null);
        String tailscaleDns = ts.dnsName();
        String tailscaleHint = ts.hint();

        if (tailscaleDns != null && ts.certDomainEnabled()) {
            boolean alreadyTailscale = !forceRegenerate
                    && Files.isRegularFile(keystorePath)
                    && Files.size(keystorePath) > 0
                    && Files.isRegularFile(tailscaleMarker)
                    && tailscaleDns.equalsIgnoreCase(Files.readString(tailscaleMarker, StandardCharsets.UTF_8).trim())
                    && !isLeafExpiringSoon(keystorePath);
            if (alreadyTailscale) {
                return new WebTlsConfig(
                        keystorePath,
                        WEB_TLS_KEYSTORE_PASSWORD,
                        WEB_TLS_KEY_ALIAS,
                        tailscaleDns,
                        true,
                        TlsMode.TAILSCALE_LETS_ENCRYPT,
                        null,
                        null);
            }
            String certFailure = tryGenerateTailscalePkcs12(certsDir, keystorePath, tailscaleDns);
            if (certFailure == null) {
                Files.writeString(tailscaleMarker, tailscaleDns + "\n", StandardCharsets.UTF_8);
                return new WebTlsConfig(
                        keystorePath,
                        WEB_TLS_KEYSTORE_PASSWORD,
                        WEB_TLS_KEY_ALIAS,
                        tailscaleDns,
                        true,
                        TlsMode.TAILSCALE_LETS_ENCRYPT,
                        null,
                        null);
            }
            tailscaleHint = "tailscale cert failed for " + tailscaleDns + ": " + certFailure;
        }

        // Fall back to Kompile's two-tier Local Root CA -> 365-day signed server leaf cert.
        Path rootCaKeystore = certsDir.resolve(ROOT_CA_KEYSTORE_FILENAME);
        Path rootCaCert = certsDir.resolve(ROOT_CA_CERT_FILENAME);
        ensureLocalRootCa(rootCaKeystore, rootCaCert);

        String primaryHost = tailscaleDns != null ? tailscaleDns : resolveLocalHostName();
        Set<String> expectedSans = collectSanEntries(primaryHost, tailscaleDns);
        if (forceRegenerate || needsLocalLeafRegeneration(keystorePath, rootCaCert, expectedSans)) {
            generateCaSignedLeafPkcs12(certsDir, rootCaKeystore, rootCaCert, keystorePath, primaryHost, expectedSans);
            Files.deleteIfExists(tailscaleMarker);
        }

        return new WebTlsConfig(
                keystorePath,
                WEB_TLS_KEYSTORE_PASSWORD,
                WEB_TLS_KEY_ALIAS,
                primaryHost,
                false,
                TlsMode.LOCAL_CA,
                rootCaCert,
                tailscaleHint);
    }

    /**
     * Inspects existing TLS files under {@code <homeDir>/certs} without running external subprocesses
     * (except an optional fast check only when requested). Safe to call from REST endpoints.
     */
    public static TlsStatus inspectStatus(Path homeDir) {
        return inspectStatus(homeDir, false);
    }

    public static TlsStatus inspectStatus(Path homeDir, boolean includeTailscaleProbe) {
        Path certsDir = certsDir(homeDir);
        Path acmeKeystore = certsDir.resolve(AcmeDns01CertificateManager.ACME_KEYSTORE_FILENAME);
        Path keystorePath = Files.isRegularFile(acmeKeystore) ? acmeKeystore : certsDir.resolve(WEB_KEYSTORE_FILENAME);
        boolean isAcmeKeystore = keystorePath.equals(acmeKeystore);
        Path rootCaCert = certsDir.resolve(ROOT_CA_CERT_FILENAME);
        Path tailscaleMarker = certsDir.resolve(TAILSCALE_MARKER_FILENAME);

        boolean caAvailable = Files.isRegularFile(rootCaCert);
        X509Certificate caCert = caAvailable ? readPemCertificate(rootCaCert) : null;
        String caSubject = caCert != null ? caCert.getSubjectX500Principal().getName() : null;
        String caFingerprint = caCert != null ? sha256Fingerprint(caCert) : null;

        String markerDns = null;
        if (Files.isRegularFile(tailscaleMarker)) {
            try {
                String raw = Files.readString(tailscaleMarker, StandardCharsets.UTF_8).trim();
                if (!raw.isBlank()) {
                    markerDns = raw;
                }
            } catch (IOException ignored) {
            }
        }

        TailscaleProbe ts = includeTailscaleProbe ? probeTailscale() : new TailscaleProbe(markerDns, markerDns != null, null);
        String tailscaleDns = ts.dnsName() != null ? ts.dnsName() : markerDns;
        String tailscaleHint = ts.hint();

        boolean keystoreExists = Files.isRegularFile(keystorePath);
        if (!keystoreExists) {
            return new TlsStatus(
                    false,
                    TlsMode.NONE,
                    false,
                    caCert != null,
                    caCert != null ? rootCaCert : null,
                    caSubject,
                    caFingerprint,
                    null,
                    null,
                    null,
                    null,
                    0L,
                    false,
                    List.of(),
                    tailscaleDns,
                    tailscaleHint,
                    caCert != null ? buildTrustCommands(rootCaCert) : Map.of());
        }

        Certificate[] chain = readKeystoreChain(keystorePath);
        X509Certificate leaf = (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate x) ? x : null;
        if (leaf == null) {
            return new TlsStatus(
                    false,
                    TlsMode.NONE,
                    false,
                    caCert != null,
                    caCert != null ? rootCaCert : null,
                    caSubject,
                    caFingerprint,
                    null,
                    null,
                    null,
                    null,
                    0L,
                    true,
                    List.of(),
                    tailscaleDns,
                    tailscaleHint,
                    caCert != null ? buildTrustCommands(rootCaCert) : Map.of());
        }

        long validityDays = Duration.between(leaf.getNotBefore().toInstant(), leaf.getNotAfter().toInstant()).toDays();
        List<String> sans = extractSanStrings(leaf);
        TlsMode mode;
        boolean browserTrusted;
        boolean needsUpgrade = false;

        if (isAcmeKeystore) {
            mode = TlsMode.ACME_LETS_ENCRYPT;
            browserTrusted = true;
            needsUpgrade = isExpiringWithin(leaf, AcmeDns01CertificateManager.RENEW_WITHIN_DAYS);
        } else if (markerDns != null && isIssuedByPublicCa(leaf)) {
            mode = TlsMode.TAILSCALE_LETS_ENCRYPT;
            browserTrusted = true;
            needsUpgrade = isExpiringWithin(leaf, RENEW_WITHIN_DAYS);
        } else if (caCert != null && chain.length >= 2 && isSignedBy(leaf, caCert)) {
            mode = TlsMode.LOCAL_CA;
            browserTrusted = false;
            needsUpgrade = validityDays > MAX_BROWSER_LEAF_VALIDITY_DAYS
                    || isExpiringWithin(leaf, RENEW_WITHIN_DAYS)
                    || !hasServerAuthEku(leaf);
        } else {
            mode = TlsMode.LEGACY_SELF_SIGNED;
            browserTrusted = false;
            needsUpgrade = true;
        }

        return new TlsStatus(
                true,
                mode,
                browserTrusted,
                caCert != null,
                caCert != null ? rootCaCert : null,
                caSubject,
                caFingerprint,
                leaf.getSubjectX500Principal().getName(),
                leaf.getIssuerX500Principal().getName(),
                leaf.getNotBefore().toInstant().toString(),
                leaf.getNotAfter().toInstant().toString(),
                validityDays,
                needsUpgrade,
                sans,
                tailscaleDns,
                tailscaleHint,
                caCert != null ? buildTrustCommands(rootCaCert) : Map.of());
    }

    /**
     * Ensures the local Root CA exists and attempts to register it in the current user's browser
     * trust store (without requiring root elevation). Always returns exact copy-pasteable commands
     * for system-wide trust and remote LAN clients.
     */
    public static TrustInstallResult installLocalRootCa(Path homeDir, boolean regenerate) throws IOException {
        return installLocalRootCa(homeDir, regenerate, false);
    }

    /**
     * Ensures the local Root CA exists and installs it into the local OS/browser trust store.
     * When {@code allowInteractiveElevation} is {@code true} on a Linux desktop session, invokes
     * {@code pkexec} (the standard OS graphical password prompt) so users never need to type
     * terminal commands.
     */
    public static TrustInstallResult installLocalRootCa(
            Path homeDir, boolean regenerate, boolean allowInteractiveElevation) throws IOException {
        WebTlsConfig config = ensureWebTlsKeystore(homeDir, true, regenerate);
        if (config.mode() == TlsMode.TAILSCALE_LETS_ENCRYPT) {
            return new TrustInstallResult(
                    true,
                    "Tailscale Let's Encrypt HTTPS certificate is already active for " + config.primaryHost()
                            + " — browsers trust it automatically without installing a local CA.",
                    config.keystorePath(),
                    "",
                    Map.of());
        }
        Path caCert = config.caCertPath() != null ? config.caCertPath() : rootCaCertPath(homeDir);
        X509Certificate parsed = readPemCertificate(caCert);
        String fp = parsed != null ? sha256Fingerprint(parsed) : "";
        Map<String, String> commands = buildTrustCommands(caCert);

        if (isLocalRootCaTrustedBySystem(caCert)) {
            return new TrustInstallResult(
                    true,
                    "Kompile Local Development CA is already trusted by this machine's system certificate store.",
                    caCert,
                    fp,
                    commands);
        }

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            Path nssDb = Path.of(System.getProperty("user.home", ""), ".pki", "nssdb");
            if (Files.isDirectory(nssDb)) {
                ProcessResult res = runProcess(
                        List.of(
                                "certutil",
                                "-d", "sql:" + nssDb,
                                "-A",
                                "-t", "C,,",
                                "-n", ROOT_CA_COMMON_NAME,
                                "-i", caCert.toString()),
                        10);
                if (res.exitCode() == 0) {
                    return new TrustInstallResult(
                            true,
                            "Installed Kompile Local Development CA into Chrome/Chromium NSS trust store (" + nssDb + "). Restart Chrome to apply.",
                            caCert,
                            fp,
                            commands);
                }
            }
            if (allowInteractiveElevation && hasGraphicalDesktop() && isCommandAvailable("pkexec")) {
                String installShell = buildLinuxSystemInstallCommand(caCert);
                if (installShell != null) {
                    ProcessResult pk = runProcess(List.of("pkexec", "/bin/sh", "-c", installShell), 60);
                    if (pk.exitCode() == 0) {
                        return new TrustInstallResult(
                                true,
                                "Installed Kompile Local Development CA into the system trust store via desktop authorization. Restart your browser to apply.",
                                caCert,
                                fp,
                                commands);
                    }
                }
            }
            return new TrustInstallResult(
                    false,
                    "Generated Kompile Local Development CA at " + caCert
                            + ". Run `kompile web trust-ca --gui` (or the command below) once to eliminate browser warnings.",
                    caCert,
                    fp,
                    commands);
        }

        if (os.contains("mac")) {
            Path loginKeychain = Path.of(System.getProperty("user.home", ""), "Library", "Keychains", "login.keychain-db");
            if (Files.isRegularFile(loginKeychain)) {
                ProcessResult res = runProcess(
                        List.of(
                                "security", "add-trusted-cert",
                                "-r", "trustRoot",
                                "-k", loginKeychain.toString(),
                                caCert.toString()),
                        30);
                if (res.exitCode() == 0) {
                    return new TrustInstallResult(
                            true,
                            "Installed Kompile Local Development CA into macOS login keychain. Restart your browser to apply.",
                            caCert,
                            fp,
                            commands);
                }
            }
        }

        if (os.contains("win")) {
            ProcessResult res = runProcess(
                    List.of("certutil", "-user", "-addstore", "Root", caCert.toString()),
                    30);
            if (res.exitCode() == 0) {
                return new TrustInstallResult(
                        true,
                        "Installed Kompile Local Development CA into Windows Current User Root store. Restart your browser to apply.",
                        caCert,
                        fp,
                        commands);
            }
        }

        return new TrustInstallResult(
                false,
                "Kompile Local Development CA is ready at " + caCert + ". Follow the OS or browser import command below.",
                caCert,
                fp,
                commands);
    }

    /**
     * Checks whether the exact {@code kompile-root-ca.crt} (matched by SHA-256 fingerprint) is
     * already present in the host OS system trust anchor directory. Pure filesystem read (no sudo).
     */
    public static boolean isLocalRootCaTrustedBySystem(Path caCertPath) {
        if (caCertPath == null || !Files.isRegularFile(caCertPath)) {
            return false;
        }
        X509Certificate expected = readPemCertificate(caCertPath);
        if (expected == null) {
            return false;
        }
        String expectedFp = sha256Fingerprint(expected);
        if (expectedFp.isBlank()) {
            return false;
        }
        List<Path> candidates = List.of(
                Path.of("/etc/pki/ca-trust/source/anchors/kompile-root-ca.crt"),
                Path.of("/usr/local/share/ca-certificates/kompile-root-ca.crt"),
                Path.of("/etc/ca-certificates/trust-source/anchors/kompile-root-ca.crt"),
                Path.of("/etc/pki/trust/anchors/kompile-root-ca.crt"));
        for (Path anchor : candidates) {
            if (Files.isRegularFile(anchor)) {
                X509Certificate installed = readPemCertificate(anchor);
                if (installed != null && expectedFp.equalsIgnoreCase(sha256Fingerprint(installed))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Encodes the public Root CA certificate as raw X.509 DER bytes (for Windows / Android `.cer`). */
    public static byte[] buildDerCertificate(X509Certificate caCert) throws IOException {
        Objects.requireNonNull(caCert, "caCert");
        try {
            return caCert.getEncoded();
        } catch (CertificateEncodingException e) {
            throw new IOException("Failed to encode Root CA as DER", e);
        }
    }

    /**
     * Builds an Apple Configuration Profile ({@code .mobileconfig}) embedding the public Root CA
     * for 1-tap trust installation on iOS, iPadOS, and macOS.
     */
    public static String buildAppleMobileConfig(X509Certificate caCert) throws IOException {
        Objects.requireNonNull(caCert, "caCert");
        byte[] der = buildDerCertificate(caCert);
        String base64Der = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        String fp = sha256Fingerprint(caCert);
        String rootUuid = UUID.nameUUIDFromBytes(("kompile-ca-profile:" + fp).getBytes(StandardCharsets.UTF_8))
                .toString().toUpperCase(Locale.ROOT);
        String certUuid = UUID.nameUUIDFromBytes(("kompile-ca-cert:" + fp).getBytes(StandardCharsets.UTF_8))
                .toString().toUpperCase(Locale.ROOT);
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n"
                + "<dict>\n"
                + "  <key>PayloadContent</key>\n"
                + "  <array>\n"
                + "    <dict>\n"
                + "      <key>PayloadCertificateFileName</key>\n"
                + "      <string>kompile-root-ca.cer</string>\n"
                + "      <key>PayloadContent</key>\n"
                + "      <data>\n" + base64Der + "\n      </data>\n"
                + "      <key>PayloadDescription</key>\n"
                + "      <string>Trusts HTTPS connections to your local Kompile Web Harness (WebGPU SecureContext).</string>\n"
                + "      <key>PayloadDisplayName</key>\n"
                + "      <string>" + ROOT_CA_COMMON_NAME + "</string>\n"
                + "      <key>PayloadIdentifier</key>\n"
                + "      <string>ai.kompile.local-ca.cert." + certUuid + "</string>\n"
                + "      <key>PayloadType</key>\n"
                + "      <string>com.apple.security.root</string>\n"
                + "      <key>PayloadUUID</key>\n"
                + "      <string>" + certUuid + "</string>\n"
                + "      <key>PayloadVersion</key>\n"
                + "      <integer>1</integer>\n"
                + "    </dict>\n"
                + "  </array>\n"
                + "  <key>PayloadDescription</key>\n"
                + "  <string>Installs the Kompile Local Development CA so Safari and Chrome trust local HTTPS without warnings.</string>\n"
                + "  <key>PayloadDisplayName</key>\n"
                + "  <string>Kompile Local HTTPS Trust</string>\n"
                + "  <key>PayloadIdentifier</key>\n"
                + "  <string>ai.kompile.local-ca.profile</string>\n"
                + "  <key>PayloadOrganization</key>\n"
                + "  <string>Kompile Local</string>\n"
                + "  <key>PayloadRemovalDisallowed</key>\n"
                + "  <false/>\n"
                + "  <key>PayloadType</key>\n"
                + "  <string>Configuration</string>\n"
                + "  <key>PayloadUUID</key>\n"
                + "  <string>" + rootUuid + "</string>\n"
                + "  <key>PayloadVersion</key>\n"
                + "  <integer>1</integer>\n"
                + "</dict>\n"
                + "</plist>\n";
    }

    /**
     * Builds a self-contained Linux shell installer embedding the public Root CA PEM.
     * Auto-detects Fedora/RHEL, Debian/Ubuntu, Arch, openSUSE, and Chrome NSS, and uses
     * {@code pkexec} on desktop sessions (GUI password dialog) or {@code sudo} in terminals.
     */
    public static String buildLinuxInstallScript(String caPem, String caFingerprint) {
        String cleanPem = Objects.requireNonNull(caPem, "caPem").trim();
        String fp = caFingerprint == null ? "" : caFingerprint.trim();
        return "#!/usr/bin/env sh\n"
                + "set -eu\n"
                + "echo \"Installing Kompile Local Development CA (SHA-256: " + fp + ")...\"\n"
                + "TMP_CA=\"$(mktemp /tmp/kompile-root-ca.XXXXXX.crt)\"\n"
                + "trap 'rm -f \"$TMP_CA\"' EXIT\n"
                + "cat <<'KOMPILE_CA_EOF' > \"$TMP_CA\"\n"
                + cleanPem + "\n"
                + "KOMPILE_CA_EOF\n"
                + "INSTALLED=0\n"
                + "if command -v certutil >/dev/null 2>&1 && [ -d \"$HOME/.pki/nssdb\" ]; then\n"
                + "  certutil -d \"sql:$HOME/.pki/nssdb\" -A -t \"C,,\" -n \"" + ROOT_CA_COMMON_NAME + "\" -i \"$TMP_CA\" && INSTALLED=1 || true\n"
                + "fi\n"
                + "ELEVATE=\"\"\n"
                + "if [ \"$(id -u)\" -eq 0 ]; then\n"
                + "  ELEVATE=\"\"\n"
                + "elif [ -n \"${DISPLAY:-}${WAYLAND_DISPLAY:-}\" ] && command -v pkexec >/dev/null 2>&1; then\n"
                + "  ELEVATE=\"pkexec\"\n"
                + "elif command -v sudo >/dev/null 2>&1; then\n"
                + "  ELEVATE=\"sudo\"\n"
                + "fi\n"
                + "if [ -d /etc/pki/ca-trust/source/anchors ] && command -v update-ca-trust >/dev/null 2>&1; then\n"
                + "  $ELEVATE sh -c \"cp '$TMP_CA' /etc/pki/ca-trust/source/anchors/kompile-root-ca.crt && chmod 644 /etc/pki/ca-trust/source/anchors/kompile-root-ca.crt && update-ca-trust\"\n"
                + "  INSTALLED=1\n"
                + "elif [ -d /usr/local/share/ca-certificates ] && command -v update-ca-certificates >/dev/null 2>&1; then\n"
                + "  $ELEVATE sh -c \"cp '$TMP_CA' /usr/local/share/ca-certificates/kompile-root-ca.crt && chmod 644 /usr/local/share/ca-certificates/kompile-root-ca.crt && update-ca-certificates\"\n"
                + "  INSTALLED=1\n"
                + "elif command -v trust >/dev/null 2>&1; then\n"
                + "  $ELEVATE trust anchor --store \"$TMP_CA\"\n"
                + "  INSTALLED=1\n"
                + "fi\n"
                + "if [ \"$INSTALLED\" -eq 1 ]; then\n"
                + "  echo \"Done! Restart Chrome/Firefox to clear HTTPS warnings for Kompile.\"\n"
                + "else\n"
                + "  echo \"Could not auto-detect Linux trust store. Import $TMP_CA in chrome://settings/certificates -> Authorities.\" >&2\n"
                + "  exit 1\n"
                + "fi\n";
    }

    private static boolean hasGraphicalDesktop() {
        String display = System.getenv("DISPLAY");
        String wayland = System.getenv("WAYLAND_DISPLAY");
        return (display != null && !display.isBlank()) || (wayland != null && !wayland.isBlank());
    }

    private static boolean isCommandAvailable(String cmd) {
        return runProcess(List.of("which", cmd), 3).exitCode() == 0;
    }

    private static String buildLinuxSystemInstallCommand(Path caCert) {
        String quoted = "'" + caCert.toAbsolutePath().toString().replace("'", "'\"'\"'") + "'";
        if (Files.isDirectory(Path.of("/etc/pki/ca-trust/source/anchors")) && isCommandAvailable("update-ca-trust")) {
            return "cp " + quoted + " /etc/pki/ca-trust/source/anchors/kompile-root-ca.crt"
                    + " && chmod 644 /etc/pki/ca-trust/source/anchors/kompile-root-ca.crt && update-ca-trust";
        }
        if (Files.isDirectory(Path.of("/usr/local/share/ca-certificates")) && isCommandAvailable("update-ca-certificates")) {
            return "cp " + quoted + " /usr/local/share/ca-certificates/kompile-root-ca.crt"
                    + " && chmod 644 /usr/local/share/ca-certificates/kompile-root-ca.crt && update-ca-certificates";
        }
        if (isCommandAvailable("trust")) {
            return "trust anchor --store " + quoted;
        }
        return null;
    }

    public static Map<String, String> buildTrustCommands(Path caCertPath) {
        String p = caCertPath.toAbsolutePath().toString();
        Map<String, String> cmds = new LinkedHashMap<>();
        cmds.put("fedora_rhel",
                "sudo cp \"" + p + "\" /etc/pki/ca-trust/source/anchors/kompile-root-ca.crt && sudo update-ca-trust");
        cmds.put("debian_ubuntu",
                "sudo cp \"" + p + "\" /usr/local/share/ca-certificates/kompile-root-ca.crt && sudo update-ca-certificates");
        cmds.put("linux_chrome_nss",
                "certutil -d sql:$HOME/.pki/nssdb -A -t \"C,,\" -n \"" + ROOT_CA_COMMON_NAME + "\" -i \"" + p + "\"");
        cmds.put("macos",
                "sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain \"" + p + "\"");
        cmds.put("windows",
                "certutil -user -addstore Root \"" + p + "\"");
        cmds.put("chrome_manual",
                "Open chrome://settings/certificates -> Authorities (or Local Certificates) -> Import kompile-root-ca.crt -> Trust for websites");
        return Collections.unmodifiableMap(cmds);
    }

    static TailscaleProbe probeTailscale() {
        ProcessResult res = runProcess(List.of("tailscale", "status", "--json"), 3);
        if (res.exitCode() != 0 || res.output().isBlank()) {
            return new TailscaleProbe(null, false, null);
        }
        try {
            JsonNode root = MAPPER.readTree(res.output());
            String dns = root.path("Self").path("DNSName").asText("").trim();
            if (dns.endsWith(".")) {
                dns = dns.substring(0, dns.length() - 1);
            }
            if (dns.isBlank()) {
                return new TailscaleProbe(null, false, null);
            }
            JsonNode certDomains = root.path("CertDomains");
            boolean enabled = false;
            if (certDomains.isArray()) {
                for (JsonNode d : certDomains) {
                    String candidate = d.asText("").trim();
                    if (candidate.endsWith(".")) {
                        candidate = candidate.substring(0, candidate.length() - 1);
                    }
                    if (dns.equalsIgnoreCase(candidate)) {
                        enabled = true;
                        break;
                    }
                }
            }
            String hint = enabled
                    ? null
                    : "Tailscale is connected (" + dns + "), but HTTPS Certificates are disabled in Tailscale Admin -> DNS (https://login.tailscale.com/admin/dns). Enable HTTPS there for zero-setup browser-trusted Let's Encrypt certs.";
            return new TailscaleProbe(dns, enabled, hint);
        } catch (Exception ignored) {
            return new TailscaleProbe(null, false, null);
        }
    }

    private static String tryGenerateTailscalePkcs12(Path certsDir, Path keystorePath, String dnsName) {
        try {
            Path crt = certsDir.resolve("tailscale.crt");
            Path key = certsDir.resolve("tailscale.key");
            ProcessResult certRes = runProcess(
                    List.of(
                            "tailscale", "cert",
                            "--cert-file", crt.toString(),
                            "--key-file", key.toString(),
                            dnsName),
                    15);
            if (certRes.exitCode() != 0 || !Files.isRegularFile(crt) || !Files.isRegularFile(key)) {
                return summarizeProcessFailure(certRes);
            }
            Path tmpP12 = certsDir.resolve("kompile-web.p12.tmp");
            Files.deleteIfExists(tmpP12);
            ProcessResult pkcsRes = runProcess(
                    List.of(
                            "openssl", "pkcs12", "-export",
                            "-in", crt.toString(),
                            "-inkey", key.toString(),
                            "-out", tmpP12.toString(),
                            "-name", WEB_TLS_KEY_ALIAS,
                            "-passout", "pass:" + WEB_TLS_KEYSTORE_PASSWORD),
                    10);
            if (pkcsRes.exitCode() != 0 || !Files.isRegularFile(tmpP12)) {
                Files.deleteIfExists(tmpP12);
                return "openssl pkcs12 failed: " + summarizeProcessFailure(pkcsRes);
            }
            Files.move(tmpP12, keystorePath, StandardCopyOption.REPLACE_EXISTING);
            restrictFilePermissions(keystorePath);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    private static void ensureLocalRootCa(Path rootCaKeystore, Path rootCaCert) throws IOException {
        boolean caValid = Files.isRegularFile(rootCaKeystore)
                && Files.isRegularFile(rootCaCert)
                && isValidRootCa(rootCaCert);
        if (caValid) {
            return;
        }

        String keytool = resolveKeytoolExecutable();
        Path tmpCaKs = rootCaKeystore.resolveSibling(ROOT_CA_KEYSTORE_FILENAME + ".tmp");
        Path tmpCaCert = rootCaCert.resolveSibling(ROOT_CA_CERT_FILENAME + ".tmp");
        Files.deleteIfExists(tmpCaKs);
        Files.deleteIfExists(tmpCaCert);

        ProcessResult genRes = runProcess(
                List.of(
                        keytool,
                        "-genkeypair",
                        "-alias", ROOT_CA_ALIAS,
                        "-keyalg", "RSA",
                        "-keysize", "2048",
                        "-storetype", "PKCS12",
                        "-keystore", tmpCaKs.toAbsolutePath().toString(),
                        "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                        "-keypass", WEB_TLS_KEYSTORE_PASSWORD,
                        "-validity", String.valueOf(ROOT_CA_VALIDITY_DAYS),
                        "-dname", "CN=" + ROOT_CA_COMMON_NAME + ", O=Kompile Local",
                        "-ext", "BasicConstraints:critical=ca:true,pathlen:0",
                        "-ext", "KeyUsage:critical=keyCertSign,cRLSign"),
                20);
        if (genRes.exitCode() != 0 || !Files.isRegularFile(tmpCaKs)) {
            Files.deleteIfExists(tmpCaKs);
            throw new IOException("Failed to generate Kompile local Root CA via keytool: " + genRes.output());
        }

        ProcessResult exportRes = runProcess(
                List.of(
                        keytool,
                        "-exportcert",
                        "-rfc",
                        "-alias", ROOT_CA_ALIAS,
                        "-keystore", tmpCaKs.toAbsolutePath().toString(),
                        "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                        "-file", tmpCaCert.toAbsolutePath().toString()),
                15);
        if (exportRes.exitCode() != 0 || !Files.isRegularFile(tmpCaCert)) {
            Files.deleteIfExists(tmpCaKs);
            Files.deleteIfExists(tmpCaCert);
            throw new IOException("Failed to export Kompile local Root CA cert via keytool: " + exportRes.output());
        }

        Files.move(tmpCaKs, rootCaKeystore, StandardCopyOption.REPLACE_EXISTING);
        Files.move(tmpCaCert, rootCaCert, StandardCopyOption.REPLACE_EXISTING);
        restrictFilePermissions(rootCaKeystore);
        setPublicReadPermissions(rootCaCert);
    }

    private static void generateCaSignedLeafPkcs12(
            Path certsDir,
            Path rootCaKeystore,
            Path rootCaCert,
            Path keystorePath,
            String primaryHost,
            Set<String> sanEntries) throws IOException {
        String keytool = resolveKeytoolExecutable();
        String san = String.join(",", sanEntries);
        String cn = (primaryHost == null || primaryHost.isBlank()) ? "localhost" : primaryHost.trim();

        Path tmpKs = certsDir.resolve(WEB_KEYSTORE_FILENAME + ".tmp");
        Path csrPath = certsDir.resolve("kompile-web.csr.tmp");
        Path signedLeafPath = certsDir.resolve("kompile-web.crt.tmp");
        Files.deleteIfExists(tmpKs);
        Files.deleteIfExists(csrPath);
        Files.deleteIfExists(signedLeafPath);

        try {
            // 1. Generate leaf keypair
            ProcessResult genLeaf = runProcess(
                    List.of(
                            keytool,
                            "-genkeypair",
                            "-alias", WEB_TLS_KEY_ALIAS,
                            "-keyalg", "RSA",
                            "-keysize", "2048",
                            "-storetype", "PKCS12",
                            "-keystore", tmpKs.toAbsolutePath().toString(),
                            "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                            "-keypass", WEB_TLS_KEYSTORE_PASSWORD,
                            "-validity", String.valueOf(LEAF_VALIDITY_DAYS),
                            "-dname", "CN=" + cn + ", O=Kompile Local"),
                    20);
            if (genLeaf.exitCode() != 0 || !Files.isRegularFile(tmpKs)) {
                throw new IOException("Failed to generate server keypair via keytool: " + genLeaf.output());
            }

            // 2. Create CSR
            ProcessResult csrRes = runProcess(
                    List.of(
                            keytool,
                            "-certreq",
                            "-alias", WEB_TLS_KEY_ALIAS,
                            "-keystore", tmpKs.toAbsolutePath().toString(),
                            "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                            "-file", csrPath.toAbsolutePath().toString()),
                    15);
            if (csrRes.exitCode() != 0 || !Files.isRegularFile(csrPath)) {
                throw new IOException("Failed to create server CSR via keytool: " + csrRes.output());
            }

            // 3. Sign CSR with Kompile Local Root CA (365-day validity, CA:FALSE, serverAuth EKU, full SANs)
            ProcessResult signRes = runProcess(
                    List.of(
                            keytool,
                            "-gencert",
                            "-rfc",
                            "-alias", ROOT_CA_ALIAS,
                            "-keystore", rootCaKeystore.toAbsolutePath().toString(),
                            "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                            "-infile", csrPath.toAbsolutePath().toString(),
                            "-outfile", signedLeafPath.toAbsolutePath().toString(),
                            "-validity", String.valueOf(LEAF_VALIDITY_DAYS),
                            "-ext", "BasicConstraints:critical=ca:false",
                            "-ext", "KeyUsage:critical=digitalSignature,keyEncipherment",
                            "-ext", "ExtendedKeyUsage=serverAuth",
                            "-ext", "SAN=" + san),
                    20);
            if (signRes.exitCode() != 0 || !Files.isRegularFile(signedLeafPath)) {
                throw new IOException("Failed to sign server cert with local Root CA via keytool: " + signRes.output());
            }

            // 4. Import Root CA as trusted cert entry so both Tomcat chain and Java TrustManagerFactory work
            ProcessResult importCa = runProcess(
                    List.of(
                            keytool,
                            "-importcert",
                            "-noprompt",
                            "-trustcacerts",
                            "-alias", ROOT_CA_ALIAS,
                            "-keystore", tmpKs.toAbsolutePath().toString(),
                            "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                            "-file", rootCaCert.toAbsolutePath().toString()),
                    15);
            if (importCa.exitCode() != 0) {
                throw new IOException("Failed to import local Root CA into server keystore: " + importCa.output());
            }

            // 5. Import signed leaf cert (completes [leaf, root-ca] chain on WEB_TLS_KEY_ALIAS)
            ProcessResult importLeaf = runProcess(
                    List.of(
                            keytool,
                            "-importcert",
                            "-noprompt",
                            "-alias", WEB_TLS_KEY_ALIAS,
                            "-keystore", tmpKs.toAbsolutePath().toString(),
                            "-storepass", WEB_TLS_KEYSTORE_PASSWORD,
                            "-file", signedLeafPath.toAbsolutePath().toString()),
                    15);
            if (importLeaf.exitCode() != 0) {
                throw new IOException("Failed to import CA-signed server cert into keystore: " + importLeaf.output());
            }

            Files.move(tmpKs, keystorePath, StandardCopyOption.REPLACE_EXISTING);
            restrictFilePermissions(keystorePath);
        } finally {
            Files.deleteIfExists(tmpKs);
            Files.deleteIfExists(csrPath);
            Files.deleteIfExists(signedLeafPath);
        }
    }

    private static boolean needsLocalLeafRegeneration(Path keystorePath, Path rootCaCert, Set<String> expectedSans) {
        if (!Files.isRegularFile(keystorePath)) {
            return true;
        }
        X509Certificate caCert = readPemCertificate(rootCaCert);
        if (caCert == null) {
            return true;
        }
        Certificate[] chain = readKeystoreChain(keystorePath);
        if (chain == null || chain.length < 2 || !(chain[0] instanceof X509Certificate leaf)) {
            return true;
        }
        if (!isSignedBy(leaf, caCert)) {
            return true;
        }
        long validityDays = Duration.between(leaf.getNotBefore().toInstant(), leaf.getNotAfter().toInstant()).toDays();
        if (validityDays > MAX_BROWSER_LEAF_VALIDITY_DAYS) {
            return true;
        }
        if (isExpiringWithin(leaf, RENEW_WITHIN_DAYS)) {
            return true;
        }
        if (!hasServerAuthEku(leaf)) {
            return true;
        }
        Set<String> presentSans = new LinkedHashSet<>();
        for (String s : extractSanStrings(leaf)) {
            presentSans.add(normalizeSanEntry(s));
        }
        for (String expected : expectedSans) {
            if (!presentSans.contains(normalizeSanEntry(expected))) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeSanEntry(String san) {
        if (san == null) {
            return "";
        }
        String lower = san.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("ip:")) {
            String rawIp = lower.substring(3).trim();
            try {
                return "ip:" + InetAddress.getByName(rawIp).getHostAddress().toLowerCase(Locale.ROOT);
            } catch (Exception ignored) {
                return lower;
            }
        }
        return lower;
    }

    private static boolean isLeafExpiringSoon(Path keystorePath) {
        Certificate[] chain = readKeystoreChain(keystorePath);
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate leaf)) {
            return true;
        }
        return isExpiringWithin(leaf, RENEW_WITHIN_DAYS);
    }

    private static boolean isValidRootCa(Path rootCaCert) {
        X509Certificate cert = readPemCertificate(rootCaCert);
        if (cert == null) {
            return false;
        }
        return cert.getBasicConstraints() >= 0 && !isExpiringWithin(cert, 30L);
    }

    private static boolean isExpiringWithin(X509Certificate cert, long days) {
        Instant threshold = Instant.now().plus(Duration.ofDays(days));
        return cert.getNotAfter().toInstant().isBefore(threshold);
    }

    private static boolean isSignedBy(X509Certificate leaf, X509Certificate issuer) {
        try {
            leaf.verify(issuer.getPublicKey());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isIssuedByPublicCa(X509Certificate leaf) {
        String issuer = leaf.getIssuerX500Principal().getName();
        String subject = leaf.getSubjectX500Principal().getName();
        return !issuer.equals(subject) && !issuer.contains(ROOT_CA_COMMON_NAME);
    }

    private static boolean hasServerAuthEku(X509Certificate cert) {
        try {
            List<String> ekus = cert.getExtendedKeyUsage();
            return ekus != null && ekus.contains(EKU_SERVER_AUTH);
        } catch (Exception ignored) {
            return false;
        }
    }

    static Certificate[] readKeystoreChain(Path keystorePath) {
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keystorePath)) {
                ks.load(in, WEB_TLS_KEYSTORE_PASSWORD.toCharArray());
            }
            return ks.getCertificateChain(WEB_TLS_KEY_ALIAS);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static X509Certificate readPemCertificate(Path pemPath) {
        try (InputStream in = Files.newInputStream(pemPath)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Certificate cert = cf.generateCertificate(in);
            return cert instanceof X509Certificate x ? x : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static List<String> extractSanStrings(X509Certificate cert) {
        List<String> out = new ArrayList<>();
        try {
            Collection<List<?>> altNames = cert.getSubjectAlternativeNames();
            if (altNames == null) {
                return out;
            }
            for (List<?> entry : altNames) {
                if (entry.size() < 2) {
                    continue;
                }
                int type = ((Number) entry.get(0)).intValue();
                String val = String.valueOf(entry.get(1));
                if (type == 2) {
                    out.add("dns:" + val);
                } else if (type == 7) {
                    out.add("ip:" + val);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static String sha256Fingerprint(X509Certificate cert) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
            StringBuilder sb = new StringBuilder(digest.length * 3);
            for (int i = 0; i < digest.length; i++) {
                if (i > 0) {
                    sb.append(':');
                }
                sb.append(String.format("%02X", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    /** Collect active non-loopback local network hosts (LAN IPv4, Tailscale IP, hostname). */
    public static List<String> collectLocalNetworkHosts() {
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        String localHost = resolveLocalHostName();
        if (localHost != null && !localHost.isBlank() && !"localhost".equalsIgnoreCase(localHost)) {
            hosts.add(localHost);
        }
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        hosts.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return List.copyOf(hosts);
    }

    static Set<String> collectSanEntries(String primaryHost, String tailscaleDns) {
        Set<String> entries = new LinkedHashSet<>();
        entries.add("dns:localhost");
        entries.add("ip:127.0.0.1");
        entries.add("ip:::1");
        if (primaryHost != null && !primaryHost.isBlank() && !primaryHost.contains(",")) {
            String clean = primaryHost.trim();
            entries.add("dns:" + clean);
            if (!clean.contains(".") && !"localhost".equalsIgnoreCase(clean)) {
                entries.add("dns:" + clean + ".local");
            }
        }
        if (tailscaleDns != null && !tailscaleDns.isBlank() && !tailscaleDns.contains(",")) {
            entries.add("dns:" + tailscaleDns.trim());
        }
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        entries.add("ip:" + addr.getHostAddress());
                    } else if (addr instanceof Inet6Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()
                            && !addr.getHostAddress().contains("%")) {
                        entries.add("ip:" + addr.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return entries;
    }

    public static String resolveLocalHostName() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) {
                return host.trim();
            }
        } catch (Exception ignored) {
        }
        return "localhost";
    }

    static String resolveKeytoolExecutable() {
        String javaExe = JavaRuntimeLocator.javaExecutable();
        if (javaExe != null && !javaExe.isBlank()) {
            Path javaPath = Path.of(javaExe);
            Path binDir = javaPath.getParent();
            if (binDir != null) {
                boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
                Path candidate = binDir.resolve(isWin ? "keytool.exe" : "keytool");
                if (Files.isExecutable(candidate)) {
                    return candidate.toAbsolutePath().toString();
                }
            }
        }
        return "keytool";
    }

    private record ProcessResult(int exitCode, String output) {
    }

    private static ProcessResult runProcess(List<String> cmd, int timeoutSeconds) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!finished) {
                p.destroyForcibly();
                return new ProcessResult(-1, "Timed out after " + timeoutSeconds + "s: " + out);
            }
            return new ProcessResult(p.exitValue(), out);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProcessResult(-1, "Interrupted");
        } catch (Exception e) {
            return new ProcessResult(-1, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private static String summarizeProcessFailure(ProcessResult res) {
        String trimmed = res.output() == null ? "" : res.output().trim();
        if (trimmed.length() > 240) {
            trimmed = trimmed.substring(0, 240) + "...";
        }
        return trimmed.isEmpty() ? ("exit " + res.exitCode()) : trimmed.replace('\n', ' ');
    }

    private static void restrictDirectoryPermissions(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }

    private static void restrictFilePermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }

    private static void setPublicReadPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }
}
