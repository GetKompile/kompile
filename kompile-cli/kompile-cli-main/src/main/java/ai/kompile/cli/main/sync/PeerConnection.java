package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Set;

/** Pinned TLS JSON-lines connection with automatic dead-socket recovery, also usable by SyncSession. */
public final class PeerConnection implements SyncTransport {
    static final int MAX_LINE = 24 * 1024 * 1024;
    private static final Set<String> NON_IDEMPOTENT_OPS = Set.of(
            "send", "apply", "judge", "delete",
            "host_computer", "host_terminal",
            "kourier_schedule_upsert", "kourier_schedule_action",
            "kourier_inbox_ack", "kourier_session_prompt");
    private final URI address;
    private final String fingerprint;
    private final String token;
    private SSLSocket socket;
    private InputStream input;
    private OutputStream output;
    private BufferedReader reader;
    private volatile int connectTimeoutMs = 10_000;
    private volatile int readTimeoutMs = 60_000;
    private volatile int connectRetries = 0;
    private volatile long retryBackoffMs = 200L;
    private volatile boolean autoReconnectOnStaleSocket = true;
    public PeerConnection(String address, String fingerprint, String token) {
        this.address = validateAddress(address);
        if (fingerprint == null || !fingerprint.matches("[A-Fa-f0-9]{64}")) throw new IllegalArgumentException("Expected a 64-hex SHA-256 fingerprint.");
        if (token == null || !token.matches("[A-Fa-f0-9]{64}")) throw new IllegalArgumentException("Invalid peer token (expected 32 random bytes in hex).");
        this.fingerprint = fingerprint; this.token = token;
    }
    public synchronized PeerConnection withTimeouts(int connectTimeoutMs, int readTimeoutMs) {
        this.connectTimeoutMs = Math.max(500, connectTimeoutMs);
        this.readTimeoutMs = Math.max(1_000, readTimeoutMs);
        if (socket != null && !socket.isClosed()) {
            try { socket.setSoTimeout(this.readTimeoutMs); } catch (IOException ignored) { }
        }
        return this;
    }
    /**
     * Enables bounded retry on fast transient connect failures (e.g. peer server mid-restart).
     * Never retries authentication rejections, TLS certificate pin mismatches, or connect timeouts.
     */
    public PeerConnection withConnectRetries(int maxRetries, long initialBackoffMs) {
        this.connectRetries = Math.max(0, Math.min(maxRetries, 5));
        this.retryBackoffMs = Math.max(50L, Math.min(initialBackoffMs, 2_000L));
        return this;
    }
    public PeerConnection withAutoReconnectOnStaleSocket(boolean enabled) {
        this.autoReconnectOnStaleSocket = enabled;
        return this;
    }
    public synchronized boolean isConnected() {
        return socket != null
                && !socket.isClosed()
                && socket.isConnected()
                && !socket.isInputShutdown()
                && !socket.isOutputShutdown();
    }
    /** Explicitly tears down any existing socket and establishes a fresh pinned TLS + auth session. */
    public synchronized void reconnect() throws IOException {
        resetSocket();
        ensure();
    }
    private synchronized void resetSocket() {
        SSLSocket prev = socket;
        socket = null;
        input = null;
        output = null;
        reader = null;
        if (prev != null) {
            try { prev.close(); } catch (IOException ignored) { }
        }
    }
    public static URI validateAddress(String address) {
        URI uri = URI.create(address);
        if (!"tls".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty()))
            throw new IllegalArgumentException("Peer address must be tls://host:port (no path, userinfo, query or fragment).");
        return uri;
    }
    private synchronized void ensure() throws IOException {
        if (isConnected()) return;
        resetSocket();
        int maxAttempts = 1 + connectRetries;
        Exception lastError = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            SSLSocket connected = null;
            try {
                connected = (SSLSocket) PeerTls.clientContext(fingerprint).getSocketFactory().createSocket();
                connected.setKeepAlive(true);
                connected.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                connected.connect(new InetSocketAddress(address.getHost(), address.getPort()), connectTimeoutMs);
                connected.setSoTimeout(readTimeoutMs);
                connected.startHandshake(); // Verify pin BEFORE transmitting token.
                InputStream in = limitedInput(connected.getInputStream());
                OutputStream out = connected.getOutputStream();
                ObjectNode auth = SyncProtocol.request(0, "auth").put("token", token);
                out.write((SyncProtocol.toLine(auth) + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                String line = readLine(in);
                JsonNode response = line != null ? SyncProtocol.mapper().readTree(line) : null;
                if (response == null || !response.path("ok").asBoolean(false) || response.path("id").asInt(-1) != 0)
                    throw new PeerAuthRejectedException("Peer authentication rejected.");
                socket = connected; input = in; output = out; reader = null;
                return;
            } catch (Exception e) {
                if (connected != null) try { connected.close(); } catch (IOException ignored) { }
                lastError = e;
                boolean retryable = (attempt + 1 < maxAttempts) && isRetryableConnectFailure(e);
                if (!retryable) {
                    throw describeConnectFailure(e);
                }
                long delayMs = Math.min(retryBackoffMs << attempt, 2_000L);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Peer connection interrupted during reconnect retry.", ie);
                }
            }
        }
        throw describeConnectFailure(lastError);
    }

    private IOException describeConnectFailure(Exception cause) {
        String endpoint = address.getHost() + ":" + address.getPort();
        for (Throwable cur = cause; cur != null; cur = cur.getCause()) {
            if (cur instanceof PeerAuthRejectedException) {
                return new IOException("Peer authentication rejected by " + endpoint + " (check pairing token).", cause);
            }
            if (cur instanceof SSLPeerUnverifiedException
                    || cur instanceof SSLHandshakeException
                    || cur instanceof CertificateException) {
                return new IOException("Peer TLS verification failed for " + endpoint + " (check certificate fingerprint).", cause);
            }
            if (cur instanceof UnknownHostException) {
                return new IOException("Peer host '" + address.getHost() + "' could not be resolved (check address or Tailscale DNS).", cause);
            }
            if (cur instanceof SocketTimeoutException) {
                return new IOException("Peer connection timed out reaching " + endpoint + " (check address, firewall, or Tailscale).", cause);
            }
            if (cur instanceof ConnectException) {
                String detail = cur.getMessage();
                String reason = (detail == null || detail.isBlank()) ? "connection refused" : detail;
                return new IOException("Peer unreachable at " + endpoint + " (" + reason + " — check that the peer listener is running).", cause);
            }
        }
        String fallbackDetail = (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank())
                ? cause.getMessage()
                : (cause != null ? cause.getClass().getSimpleName() : "unknown error");
        return new IOException("Peer connection failed for " + endpoint + " (" + fallbackDetail + " — check address, certificate fingerprint, and token).", cause);
    }
    private static boolean isRetryableConnectFailure(Throwable e) {
        if (e == null) return false;
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof PeerAuthRejectedException
                    || cur instanceof SSLHandshakeException
                    || cur instanceof SSLPeerUnverifiedException
                    || cur instanceof CertificateException
                    || cur instanceof SocketTimeoutException) {
                return false;
            }
        }
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof ConnectException || cur instanceof SocketException || cur instanceof EOFException) {
                return true;
            }
        }
        return false;
    }
    private static boolean isIdempotentRequest(ObjectNode request) {
        String op = request != null ? request.path("op").asText("") : "";
        return !NON_IDEMPOTENT_OPS.contains(op);
    }
    private static final class PeerAuthRejectedException extends IOException {
        PeerAuthRejectedException(String message) { super(message); }
    }
    @Override public OutputStream stdin() throws IOException { ensure(); return output; }
    @Override public InputStream stdout() throws IOException { ensure(); return input; }
    @Override public String describe() { return address.toString(); }
    public synchronized JsonNode request(ObjectNode request) throws IOException {
        boolean wasConnected = isConnected();
        boolean[] wrote = new boolean[] { false };
        try {
            ensure();
            if (reader == null) reader = SyncProtocol.reader(input);
            return SyncProtocol.exchange(reader, line -> {
                output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                output.flush();
                wrote[0] = true;
            }, request);
        } catch (IOException firstError) {
            resetSocket();
            boolean canRetry = wasConnected && autoReconnectOnStaleSocket
                    && (!wrote[0] || isIdempotentRequest(request));
            if (!canRetry) {
                throw firstError;
            }
            try {
                ensure();
                if (reader == null) reader = SyncProtocol.reader(input);
                return SyncProtocol.exchange(reader, line -> {
                    output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    output.flush();
                }, request);
            } catch (IOException retryError) {
                resetSocket();
                retryError.addSuppressed(firstError);
                throw retryError;
            }
        }
    }

    /**
     * Sends one JSON-lines request and delivers any intermediate {@code {"stream": true}} frames
     * with matching {@code id} to {@code onStreamFrame} until the final response frame arrives.
     */
    public synchronized JsonNode requestStreaming(
            ObjectNode request, java.util.function.Consumer<JsonNode> onStreamFrame) throws IOException {
        boolean wasConnected = isConnected();
        boolean[] sawFrame = new boolean[] { false };
        boolean[] wrote = new boolean[] { false };
        try {
            return executeStreamingRequest(request, onStreamFrame, wrote, sawFrame);
        } catch (IOException firstError) {
            resetSocket();
            boolean canRetry = wasConnected && autoReconnectOnStaleSocket && !sawFrame[0]
                    && (!wrote[0] || isIdempotentRequest(request));
            if (!canRetry) {
                throw firstError;
            }
            try {
                return executeStreamingRequest(request, onStreamFrame, new boolean[1], new boolean[1]);
            } catch (IOException retryError) {
                resetSocket();
                retryError.addSuppressed(firstError);
                throw retryError;
            }
        }
    }

    private JsonNode executeStreamingRequest(
            ObjectNode request,
            java.util.function.Consumer<JsonNode> onStreamFrame,
            boolean[] wrote,
            boolean[] sawFrame) throws IOException {
        ensure();
        if (reader == null) reader = SyncProtocol.reader(input);
        int id = request.path("id").asInt();
        output.write((SyncProtocol.toLine(request) + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
        wrote[0] = true;
        while (true) {
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("Peer closed connection while streaming response.");
            }
            JsonNode frame = SyncProtocol.mapper().readTree(line);
            if (frame == null || !frame.isObject()) {
                throw new IOException("Invalid JSON frame from peer.");
            }
            if (frame.path("id").asInt(-1) != id) {
                throw new IOException("Mismatched peer response id: expected " + id + " got " + frame.path("id").asText());
            }
            if (frame.path("stream").asBoolean(false)) {
                sawFrame[0] = true;
                if (onStreamFrame != null) {
                    onStreamFrame.accept(frame);
                }
                continue;
            }
            return frame;
        }
    }
    /**
     * Connects to a peer listener over TLS on a trusted network, reads its X.509 SHA-256
     * fingerprint directly from the TLS handshake, and requests {@code op=discover} to
     * automatically pull its pairing token, {@code homeId}, {@code hostname}, and exposed families.
     */
    public static ObjectNode probeDiscovery(String address) throws IOException {
        URI uri = validateAddress(address);
        SSLSocket conn = null;
        try {
            conn = (SSLSocket) PeerTls.discoveryClientContext().getSocketFactory().createSocket();
            conn.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            conn.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 10_000);
            conn.setSoTimeout(10_000);
            conn.startHandshake();
            Certificate[] certs = conn.getSession().getPeerCertificates();
            if (certs == null || certs.length == 0 || !(certs[0] instanceof X509Certificate x509)) {
                throw new IOException("Peer did not present an X.509 certificate.");
            }
            String observedFp = PeerTls.sha256(x509);
            InputStream in = limitedInput(conn.getInputStream());
            OutputStream out = conn.getOutputStream();
            ObjectNode req = SyncProtocol.request(0, "discover");
            out.write((SyncProtocol.toLine(req) + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            String line = readLine(in, 65_536);
            if (line == null) {
                throw new IOException("Peer closed connection during auto-discovery.");
            }
            JsonNode parsed = SyncProtocol.mapper().readTree(line);
            if (parsed == null || !parsed.isObject()) {
                throw new IOException("Invalid discovery response from peer.");
            }
            if (!parsed.path("ok").asBoolean(false)) {
                throw new IOException(parsed.path("error").asText("Peer rejected auto-discovery."));
            }
            ObjectNode result = (ObjectNode) parsed;
            String claimedFp = result.path("fingerprint").asText("").trim();
            if (!claimedFp.isEmpty() && !claimedFp.equalsIgnoreCase(observedFp)) {
                throw new IOException("Peer discovery fingerprint mismatch against TLS certificate.");
            }
            result.put("fingerprint", observedFp);
            String token = result.path("token").asText("").trim();
            if (!token.matches("[A-Fa-f0-9]{64}")) {
                throw new IOException("Peer discovery response did not include a valid connection token.");
            }
            return result;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to auto-discover peer at " + address + ": " + e.getMessage(), e);
        } finally {
            if (conn != null) {
                try { conn.close(); } catch (IOException ignored) { }
            }
        }
    }

    @Override public synchronized void close() { resetSocket(); }
    /** Count bytes before UTF-8 decode, including when SyncSession wraps the stream in a BufferedReader. */
    static InputStream limitedInput(InputStream input) {
        return new FilterInputStream(input) {
            private int lineBytes;
            private void count(int b) throws IOException {
                if (b == '\n') lineBytes = 0;
                else if (++lineBytes > MAX_LINE) throw new IOException("Peer frame exceeds limit.");
            }
            @Override public int read() throws IOException { int b = in.read(); if (b >= 0) count(b); return b; }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = in.read(b, off, len); for (int i = off; i < off + n; i++) count(b[i] & 255); return n;
            }
        };
    }
    public static String readLine(InputStream input) throws IOException { return readLine(input, MAX_LINE); }
    static String readLine(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = input.read()) != -1) {
            if (b == '\n') return buffer.toString(StandardCharsets.UTF_8);
            if (buffer.size() == maximum) throw new IOException("Peer frame exceeds limit.");
            buffer.write(b);
        }
        if (buffer.size() != 0) throw new EOFException("Truncated peer frame.");
        return null;
    }
}
