package ai.kompile.cli.main.sync;

import javax.net.ssl.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Private on-disk identity and certificate pinning. Never uses a trust-all TLS context. */
public final class PeerTls {
    static volatile boolean simulateNonPosixForTests = false;

    private PeerTls() { }

    static boolean supportsPosix(Path path) {
        if (simulateNonPosixForTests || path == null) return false;
        try {
            return Files.getFileStore(path).supportsFileAttributeView("posix");
        } catch (IOException | UnsupportedOperationException ignored) {
            return false;
        }
    }

    private static void restrictPrivate(Path path, boolean directory) throws IOException {
        if (supportsPosix(path)) {
            Files.setPosixFilePermissions(path,
                    PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        java.io.File file = path.toFile();
        file.setReadable(false, false);
        file.setWritable(false, false);
        if (directory) file.setExecutable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
        if (directory) file.setExecutable(true, true);
    }

    static String resolveKeytoolExecutable() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        Path binDir = Path.of(System.getProperty("java.home"), "bin");
        if (os.contains("win")) {
            Path exe = binDir.resolve("keytool.exe");
            if (Files.isRegularFile(exe)) return exe.toString();
        }
        Path unix = binDir.resolve("keytool");
        if (Files.isExecutable(unix)) return unix.toString();
        return os.contains("win") ? "keytool.exe" : "keytool";
    }

    public static void init(Path directory) throws Exception {
        Path dir = directory.toAbsolutePath().normalize();
        SyncPaths.rejectLinks(dir);
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Identity directory already exists; refusing to replace it.");
        Files.createDirectories(dir.getParent());
        if (supportsPosix(dir.getParent())) {
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(dir);
            restrictPrivate(dir, true);
        }
        privateWrite(dir.resolve("password"), randomSecret());
        privateWrite(dir.resolve("token"), randomSecret());
        String executable = resolveKeytoolExecutable();
        Process process = new ProcessBuilder(executable, "-genkeypair", "-alias", "kompile-peer", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=Kompile Peer", "-validity", "3650", "-storetype", "PKCS12",
                "-keystore", dir.resolve("identity.p12").toString(), "-storepass:file", dir.resolve("password").toString(), "-noprompt")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        boolean finished;
        try { finished = process.waitFor(30, TimeUnit.SECONDS); }
        catch (InterruptedException e) { process.destroyForcibly(); Thread.currentThread().interrupt(); throw e; }
        if (!finished) { process.destroyForcibly(); throw new IOException("Peer identity keytool timed out."); }
        if (process.exitValue() != 0) throw new IOException("Peer identity generation failed; check keytool availability. Partial identity directory retained for inspection.");
        restrictPrivate(dir.resolve("identity.p12"), false);
    }
    private static String randomSecret() {
        byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes); return HexFormat.of().formatHex(bytes);
    }
    private static void privateWrite(Path file, String text) throws IOException {
        Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        boolean posix = supportsPosix(file.getParent());
        try (var channel = posix
                ? Files.newByteChannel(file, options, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.newByteChannel(file, options)) {
            var buffer = java.nio.ByteBuffer.wrap(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            while (buffer.hasRemaining()) channel.write(buffer);
        }
        if (!posix) {
            restrictPrivate(file, false);
        }
    }
    public static String readSecret(Path path) throws IOException {
        String value = new String(privateBytes(path, 4096), java.nio.charset.StandardCharsets.UTF_8).trim();
        if (value.isBlank() || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) throw new IOException("Invalid peer secret file.");
        return value;
    }
    /**
     * Persists an auto-discovered peer's token locally under {@code <kompile-home>/peer/tokens/<peer>.token}
     * with owner-only POSIX permissions ({@code chmod 600}).
     */
    public static Path savePeerToken(Path kompileHome, String peerName, String token) throws IOException {
        if (token == null || !token.matches("[A-Fa-f0-9]{64}")) {
            throw new IOException("Invalid peer token received during discovery.");
        }
        Path home = kompileHome.toAbsolutePath().normalize();
        Path peerDir = home.resolve("peer");
        Path tokensDir = peerDir.resolve("tokens");
        Files.createDirectories(tokensDir);
        try {
            Files.setPosixFilePermissions(tokensDir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) { }
        Path target = tokensDir.resolve(peerName + ".token").toAbsolutePath().normalize();
        SyncPaths.rejectLinks(target);
        Path tmp = Files.createTempFile(tokensDir, peerName + "-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) { }
            Files.writeString(tmp, token, java.nio.charset.StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) { }
        } finally {
            Files.deleteIfExists(tmp);
        }
        return target;
    }
    private static byte[] privateBytes(Path file, int maximum) throws IOException {
        Path target = file.toAbsolutePath().normalize(); SyncPaths.rejectLinks(target);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Peer token/credential file not found on this host: " + target
                    + ". Copy the peer's token file locally (owner-only permissions; chmod 600 on Unix), or omit --token-file and --fingerprint to auto-pull from a broadcasting peer.");
        }
        if (supportsPosix(target)) {
            var permissions = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
            if (!PosixFilePermissions.fromString("rw-------").containsAll(permissions)) {
                throw new IOException("Peer credential files must be owner-only (chmod 600).");
            }
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Peer credential is not a regular file.");
        return SyncPaths.readAnchoredBytes(target, maximum);
    }
    private static KeyStore store(Path file, Path passwordFile) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(privateBytes(file, 1024 * 1024)), readSecret(passwordFile).toCharArray()); return store;
    }
    public static String fingerprint(Path file, Path passwordFile) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(store(file, passwordFile).getCertificate("kompile-peer").getEncoded()));
    }
    public static SSLContext serverContext(Path file, Path passwordFile) throws Exception {
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store(file, passwordFile), readSecret(passwordFile).toCharArray());
        SSLContext context = SSLContext.getInstance("TLS"); context.init(factory.getKeyManagers(), null, new SecureRandom()); return context;
    }
    public static SSLContext clientContext(String fingerprint) throws Exception {
        if (fingerprint == null || !fingerprint.matches("[A-Fa-f0-9]{64}")) throw new IllegalArgumentException("Expected SHA-256 certificate fingerprint (64 hex digits).");
        byte[] pin = HexFormat.of().parseHex(fingerprint);
        // X509ExtendedTrustManager handles identity via exact SHA-256 cert pinning for both
        // SSLSocket (PeerConnection) and SSLEngine (JDK HttpClient) without requiring per-IP SANs.
        X509ExtendedTrustManager trust = new X509ExtendedTrustManager() {
            private void verifyPin(X509Certificate[] chain) throws CertificateException {
                try {
                    if (chain == null || chain.length == 0) throw new CertificateException("Missing certificate.");
                    chain[0].checkValidity();
                    if (!MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())))
                        throw new CertificateException("Peer certificate pin mismatch.");
                } catch (GeneralSecurityException e) { throw new CertificateException("Peer certificate rejected.", e); }
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException { throw new CertificateException("Client certificates not supported."); }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth, Socket socket) throws CertificateException { throw new CertificateException("Client certificates not supported."); }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth, SSLEngine engine) throws CertificateException { throw new CertificateException("Client certificates not supported."); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException { verifyPin(chain); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth, Socket socket) throws CertificateException { verifyPin(chain); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth, SSLEngine engine) throws CertificateException { verifyPin(chain); }
        };
        SSLContext context = SSLContext.getInstance("TLS"); context.init(null, new TrustManager[]{trust}, new SecureRandom()); return context;
    }
    /**
     * TLS client context used ONLY during explicit trusted-network peer auto-discovery
     * ({@code op=discover}) so the caller can inspect and pin the peer's X.509 SHA-256
     * certificate fingerprint on first connect. Subsequent connections always use
     * {@link #clientContext(String)} with strict certificate pinning.
     */
    public static SSLContext discoveryClientContext() throws Exception {
        X509ExtendedTrustManager tofu = new X509ExtendedTrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth) { }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth, Socket socket) { }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth, SSLEngine engine) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing peer certificate.");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth, Socket socket) throws CertificateException {
                checkServerTrusted(chain, auth);
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth, SSLEngine engine) throws CertificateException {
                checkServerTrusted(chain, auth);
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{tofu}, new SecureRandom());
        return context;
    }
    /** Computes the lowercase 64-hex SHA-256 fingerprint of an X.509 certificate. */
    public static String sha256(X509Certificate cert) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    }
}
