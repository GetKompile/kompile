package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;

/** Pinned TLS JSON-lines connection, also usable by the existing SyncSession. */
public final class PeerConnection implements SyncTransport {
    static final int MAX_LINE = 24 * 1024 * 1024;
    private final URI address;
    private final String fingerprint;
    private final String token;
    private SSLSocket socket;
    private InputStream input;
    private OutputStream output;
    private BufferedReader reader;
    private volatile int connectTimeoutMs = 10_000;
    private volatile int readTimeoutMs = 60_000;
    public PeerConnection(String address, String fingerprint, String token) {
        this.address = validateAddress(address);
        if (fingerprint == null || !fingerprint.matches("[A-Fa-f0-9]{64}")) throw new IllegalArgumentException("Expected a 64-hex SHA-256 fingerprint.");
        if (token == null || !token.matches("[A-Fa-f0-9]{64}")) throw new IllegalArgumentException("Invalid peer token (expected 32 random bytes in hex).");
        this.fingerprint = fingerprint; this.token = token;
    }
    public PeerConnection withTimeouts(int connectTimeoutMs, int readTimeoutMs) {
        this.connectTimeoutMs = Math.max(500, connectTimeoutMs);
        this.readTimeoutMs = Math.max(1_000, readTimeoutMs);
        return this;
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
        if (socket != null) return;
        SSLSocket connected = null;
        try {
            connected = (SSLSocket) PeerTls.clientContext(fingerprint).getSocketFactory().createSocket();
            connected.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            connected.connect(new InetSocketAddress(address.getHost(), address.getPort()), connectTimeoutMs);
            connected.setSoTimeout(readTimeoutMs); connected.startHandshake(); // Verify pin BEFORE transmitting token.
            InputStream in = limitedInput(connected.getInputStream());
            OutputStream out = connected.getOutputStream();
            ObjectNode auth = SyncProtocol.request(0, "auth").put("token", token);
            out.write((SyncProtocol.toLine(auth) + "\n").getBytes(StandardCharsets.UTF_8)); out.flush();
            JsonNode response = SyncProtocol.mapper().readTree(readLine(in));
            if (response == null || !response.path("ok").asBoolean(false) || response.path("id").asInt(-1) != 0)
                throw new IOException("Peer authentication rejected.");
            socket = connected; input = in; output = out;
        } catch (Exception e) {
            if (connected != null) try { connected.close(); } catch (IOException ignored) { }
            throw new IOException("Peer connection/authentication failed (check address, certificate fingerprint and token).", e);
        }
    }
    @Override public OutputStream stdin() throws IOException { ensure(); return output; }
    @Override public InputStream stdout() throws IOException { ensure(); return input; }
    @Override public String describe() { return address.toString(); }
    public synchronized JsonNode request(ObjectNode request) throws IOException {
        ensure(); if (reader == null) reader = SyncProtocol.reader(input);
        return SyncProtocol.exchange(reader, line -> { output.write((line + "\n").getBytes(StandardCharsets.UTF_8)); output.flush(); }, request);
    }

    /**
     * Sends one JSON-lines request and delivers any intermediate {@code {"stream": true}} frames
     * with matching {@code id} to {@code onStreamFrame} until the final response frame arrives.
     */
    public synchronized JsonNode requestStreaming(
            ObjectNode request, java.util.function.Consumer<JsonNode> onStreamFrame) throws IOException {
        ensure();
        if (reader == null) reader = SyncProtocol.reader(input);
        int id = request.path("id").asInt();
        output.write((SyncProtocol.toLine(request) + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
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

    @Override public synchronized void close() { if (socket != null) try { socket.close(); } catch (IOException ignored) { } }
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
