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

import ai.kompile.cli.common.web.AcmeDns01CertificateManager.AcmeRequest;
import ai.kompile.cli.common.web.AcmeDns01CertificateManager.Dns01Solver;
import ai.kompile.cli.common.web.WebTlsKeystoreManager.TlsMode;
import ai.kompile.cli.common.web.WebTlsKeystoreManager.WebTlsConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Zero-config public LAN/Tailscale HTTPS certificate manager powered by the Kompile Direct DNS-01
 * broker ({@code https://direct-dns.getkompile.com}).
 *
 * <p>Gives any user who installs Kompile a real, browser-trusted Let's Encrypt wildcard certificate
 * ({@code *.<node-id>.direct.getkompile.com}) and private LAN {@code A} records
 * ({@code 192-168-1-194.<node-id>.direct.getkompile.com -> 192.168.1.194}) with zero domain
 * purchase, zero Cloudflare setup, zero Tailscale requirement, and zero local Root CA installs.
 * The node's TLS private key is generated locally and never leaves the user's machine.</p>
 */
public final class KompileDirectCertificateManager {

    public static final String DEFAULT_BROKER_URL = "https://direct-dns.getkompile.com";
    public static final String BROKER_URL_ENV = "KOMPILE_DIRECT_BROKER_URL";
    public static final String NODE_KEY_FILENAME = "kompile-direct-node.key";
    public static final String NODE_PUB_FILENAME = "kompile-direct-node.pub";
    public static final String DIRECT_STATE_FILENAME = "kompile-direct-state.json";

    private static final String BASE32_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64U = Base64.getUrlEncoder().withoutPadding();

    private KompileDirectCertificateManager() {
    }

    public record DirectRequest(
            String brokerUrl,
            String email,
            boolean staging,
            String acmeDirectoryUrlOverride,
            int propagationWaitSeconds,
            List<String> ipOverrides) {

        public String effectiveBrokerUrl() {
            if (brokerUrl != null && !brokerUrl.isBlank()) {
                return stripTrailingSlash(brokerUrl.trim());
            }
            String env = System.getenv(BROKER_URL_ENV);
            if (env != null && !env.isBlank()) {
                return stripTrailingSlash(env.trim());
            }
            return DEFAULT_BROKER_URL;
        }
    }

    public record DirectRegistration(
            String nodeId,
            String baseDomain,
            String wildcardDomain,
            List<String> hosts) {
    }

    public static WebTlsConfig ensureDirectCertificate(
            Path homeDir,
            DirectRequest request,
            boolean forceRenew) throws IOException {
        Objects.requireNonNull(homeDir, "homeDir");
        Objects.requireNonNull(request, "request");
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        return ensureDirectCertificate(homeDir, request, forceRenew, http);
    }

    static WebTlsConfig ensureDirectCertificate(
            Path homeDir,
            DirectRequest request,
            boolean forceRenew,
            HttpClient http) throws IOException {
        Path certsDir = WebTlsKeystoreManager.certsDir(homeDir);
        Files.createDirectories(certsDir);

        KeyPair nodeKey;
        String nodeId;
        try {
            nodeKey = loadOrCreateNodeKeyPair(certsDir);
            nodeId = deriveNodeId(rawEd25519PublicKey(nodeKey.getPublic()));
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to initialize Kompile Direct Ed25519 node identity: " + e.getMessage(), e);
        }

        List<String> ips = (request.ipOverrides() != null && !request.ipOverrides().isEmpty())
                ? request.ipOverrides()
                : collectPrivateLanAndTailscaleIpv4s();
        if (ips.isEmpty()) {
            throw new IOException("No active private LAN (10/8, 172.16/12, 192.168/16) or Tailscale (100.64/10) "
                    + "IPv4 addresses found on this host.");
        }

        String brokerUrl = request.effectiveBrokerUrl();
        DirectRegistration reg = registerHostIps(http, brokerUrl, nodeKey, nodeId, ips);
        String primaryHost = reg.hosts().isEmpty() ? reg.wildcardDomain() : reg.hosts().get(0);
        saveDirectState(certsDir, reg, brokerUrl);

        if (!forceRenew) {
            WebTlsConfig cached = AcmeDns01CertificateManager.loadValidCachedAcmeCert(homeDir, reg.wildcardDomain());
            if (cached != null) {
                return new WebTlsConfig(
                        cached.keystorePath(),
                        cached.password(),
                        cached.alias(),
                        primaryHost,
                        false,
                        TlsMode.ACME_LETS_ENCRYPT,
                        null,
                        null);
            }
        }

        AcmeRequest acmeReq = new AcmeRequest(
                reg.wildcardDomain(),
                request.email(),
                "direct",
                null,
                null,
                request.staging(),
                request.acmeDirectoryUrlOverride(),
                request.propagationWaitSeconds());
        Dns01Solver solver = new KompileDirectBrokerSolver(http, brokerUrl, nodeKey, nodeId);
        WebTlsConfig minted = AcmeDns01CertificateManager.obtainCertificate(homeDir, acmeReq, solver, http);
        return new WebTlsConfig(
                minted.keystorePath(),
                minted.password(),
                minted.alias(),
                primaryHost,
                false,
                TlsMode.ACME_LETS_ENCRYPT,
                null,
                null);
    }

    /** Returns the saved primary LAN FQDN (e.g. {@code 192-168-1-194.<node>.direct.getkompile.com}) if present. */
    public static String loadSavedPrimaryHost(Path homeDir) {
        if (homeDir == null) {
            return null;
        }
        Path state = WebTlsKeystoreManager.certsDir(homeDir).resolve(DIRECT_STATE_FILENAME);
        if (!Files.isRegularFile(state)) {
            return null;
        }
        try {
            JsonNode n = MAPPER.readTree(state.toFile());
            String host = n.path("primaryHost").asText("").trim();
            return host.isEmpty() ? null : host;
        } catch (IOException ignored) {
            return null;
        }
    }

    static DirectRegistration registerHostIps(
            HttpClient http,
            String brokerUrl,
            KeyPair nodeKey,
            String nodeId,
            List<String> ips) throws IOException {
        ObjectNode payload = MAPPER.createObjectNode();
        ArrayNode arr = payload.putArray("ips");
        for (String ip : ips) {
            arr.add(ip);
        }
        JsonNode resp = postSignedBroker(http, brokerUrl, "/v1/host/register", payload, nodeKey, nodeId);
        String baseDomain = resp.path("baseDomain").asText("").trim();
        String wildcard = resp.path("wildcardDomain").asText("").trim();
        List<String> hosts = new ArrayList<>();
        for (JsonNode h : resp.path("hosts")) {
            String s = h.asText("").trim();
            if (!s.isEmpty()) {
                hosts.add(s);
            }
        }
        if (wildcard.isEmpty()) {
            throw new IOException("Kompile Direct broker /v1/host/register returned empty wildcardDomain: " + resp);
        }
        return new DirectRegistration(nodeId, baseDomain, wildcard, List.copyOf(hosts));
    }

    static final class KompileDirectBrokerSolver implements Dns01Solver {
        private final HttpClient http;
        private final String brokerUrl;
        private final KeyPair nodeKey;
        private final String nodeId;

        KompileDirectBrokerSolver(HttpClient http, String brokerUrl, KeyPair nodeKey, String nodeId) {
            this.http = http;
            this.brokerUrl = brokerUrl;
            this.nodeKey = nodeKey;
            this.nodeId = nodeId;
        }

        @Override
        public void present(String fqdn, String txtValue) throws IOException {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("txtValue", txtValue);
            postSignedBroker(http, brokerUrl, "/v1/challenge/present", payload, nodeKey, nodeId);
        }

        @Override
        public void cleanup(String fqdn, String txtValue) throws IOException {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("txtValue", txtValue);
            postSignedBroker(http, brokerUrl, "/v1/challenge/cleanup", payload, nodeKey, nodeId);
        }
    }

    private static JsonNode postSignedBroker(
            HttpClient http,
            String brokerUrl,
            String path,
            ObjectNode payload,
            KeyPair nodeKey,
            String nodeId) throws IOException {
        byte[] bodyBytes = MAPPER.writeValueAsBytes(payload);
        long nowSec = Instant.now().getEpochSecond();
        String ts = Long.toString(nowSec);
        String pubKeyB64;
        String sigB64;
        try {
            byte[] rawPub = rawEd25519PublicKey(nodeKey.getPublic());
            pubKeyB64 = B64U.encodeToString(rawPub);
            String bodyHashHex = sha256Hex(bodyBytes);
            String canonical = "POST\n" + path + "\n" + ts + "\n" + bodyHashHex;
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(nodeKey.getPrivate());
            signer.update(canonical.getBytes(StandardCharsets.UTF_8));
            sigB64 = B64U.encodeToString(signer.sign());
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to sign Kompile Direct broker request: " + e.getMessage(), e);
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(brokerUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Kompile-Node-Id", nodeId)
                .header("X-Kompile-PubKey", pubKeyB64)
                .header("X-Kompile-Timestamp", ts)
                .header("X-Kompile-Signature", sigB64)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Kompile Direct broker " + path + " failed (HTTP "
                        + resp.statusCode() + "): " + resp.body());
            }
            return MAPPER.readTree(resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted contacting Kompile Direct broker", e);
        }
    }

    static KeyPair loadOrCreateNodeKeyPair(Path certsDir) throws IOException, GeneralSecurityException {
        Files.createDirectories(certsDir);
        Path keyPath = certsDir.resolve(NODE_KEY_FILENAME);
        Path pubPath = certsDir.resolve(NODE_PUB_FILENAME);
        if (Files.isRegularFile(keyPath) && Files.isRegularFile(pubPath)) {
            KeyFactory kf = KeyFactory.getInstance("Ed25519");
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(decodePem(Files.readString(keyPath, StandardCharsets.UTF_8))));
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(decodePem(Files.readString(pubPath, StandardCharsets.UTF_8))));
            return new KeyPair(pub, priv);
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        Files.writeString(keyPath, encodePem("PRIVATE KEY", kp.getPrivate().getEncoded()), StandardCharsets.UTF_8);
        Files.writeString(pubPath, encodePem("PUBLIC KEY", kp.getPublic().getEncoded()), StandardCharsets.UTF_8);
        restrictPosixOwnerOnly(keyPath);
        return kp;
    }

    /** Extracts the raw 32-byte Ed25519 public key from a standard X.509 SubjectPublicKeyInfo encoding. */
    static byte[] rawEd25519PublicKey(PublicKey pub) throws GeneralSecurityException {
        byte[] spki = pub.getEncoded();
        if (spki == null || spki.length < 32) {
            throw new GeneralSecurityException("Unexpected Ed25519 SPKI encoding length");
        }
        return Arrays.copyOfRange(spki, spki.length - 32, spki.length);
    }

    /** Deterministic 16-char lowercase RFC-4648 base32 node ID derived from SHA-256(raw32PubKey). */
    static String deriveNodeId(byte[] rawEd25519PubKey) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawEd25519PubKey);
        return encodeBase32Lower(digest, 16);
    }

    static String encodeBase32Lower(byte[] bytes, int maxChars) {
        int bits = 0;
        int value = 0;
        StringBuilder out = new StringBuilder(maxChars);
        for (int i = 0; i < bytes.length && out.length() < maxChars; i++) {
            value = (value << 8) | (bytes[i] & 0xFF);
            bits += 8;
            while (bits >= 5 && out.length() < maxChars) {
                out.append(BASE32_ALPHABET.charAt((value >>> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0 && out.length() < maxChars) {
            out.append(BASE32_ALPHABET.charAt((value << (5 - bits)) & 31));
        }
        return out.toString();
    }

    static String sha256Hex(byte[] data) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    /**
     * Collects active non-loopback RFC1918 LAN IPv4s first, followed by Tailscale/CGNAT (100.64/10)
     * IPv4s, skipping Docker/virtual bridge interfaces where possible.
     */
    static List<String> collectPrivateLanAndTailscaleIpv4s() {
        Set<String> lanIps = new LinkedHashSet<>();
        Set<String> tailscaleIps = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                String name = iface.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("docker") || name.startsWith("br-") || name.startsWith("virbr")
                        || name.startsWith("veth") || name.startsWith("cni") || name.startsWith("podman")) {
                    continue;
                }
                for (InetAddress addr : Collections.list(iface.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (isRfc1918(ip)) {
                        lanIps.add(ip);
                    } else if (isTailscaleCgnat(ip)) {
                        tailscaleIps.add(ip);
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall through with whatever was collected
        }
        List<String> combined = new ArrayList<>(lanIps.size() + tailscaleIps.size());
        combined.addAll(lanIps);
        combined.addAll(tailscaleIps);
        return combined.size() > 8 ? combined.subList(0, 8) : combined;
    }

    static boolean isRfc1918(String ip) {
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
    }

    static boolean isTailscaleCgnat(String ip) {
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        return a == 100 && b >= 64 && b <= 127;
    }

    private static void saveDirectState(Path certsDir, DirectRegistration reg, String brokerUrl) {
        try {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("nodeId", reg.nodeId());
            node.put("baseDomain", reg.baseDomain());
            node.put("wildcardDomain", reg.wildcardDomain());
            node.put("brokerUrl", brokerUrl);
            if (!reg.hosts().isEmpty()) {
                node.put("primaryHost", reg.hosts().get(0));
            }
            ArrayNode hostsArr = node.putArray("hosts");
            for (String h : reg.hosts()) {
                hostsArr.add(h);
            }
            Path state = certsDir.resolve(DIRECT_STATE_FILENAME);
            Files.writeString(state, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n",
                    StandardCharsets.UTF_8);
            restrictPosixOwnerOnly(state);
        } catch (IOException ignored) {
            // Best-effort state persistence
        }
    }

    private static String stripTrailingSlash(String url) {
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private static String encodePem(String label, byte[] der) {
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + label + "-----\n" + b64 + "\n-----END " + label + "-----\n";
    }

    private static byte[] decodePem(String pem) {
        String cleaned = pem.replaceAll("-----BEGIN [^-]+-----", "")
                .replaceAll("-----END [^-]+-----", "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(cleaned);
    }

    private static void restrictPosixOwnerOnly(Path path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows / non-POSIX
        }
    }
}
