package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import javax.net.ssl.*;
import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bounded, serialized authenticated sessions prevent overlapping sync writes within one listener. */
public final class PeerServer implements AutoCloseable {
    private static final int MAX_CONSECUTIVE_ACCEPT_ERRORS = 50;
    @FunctionalInterface
    interface FrameEmitter {
        void emit(ObjectNode frame) throws IOException;
    }

    private static final ThreadLocal<InetAddress> CURRENT_REMOTE_ADDRESS = new ThreadLocal<>();
    private static final ThreadLocal<FrameEmitter> CURRENT_FRAME_EMITTER = new ThreadLocal<>();
    private final SSLServerSocket server;
    private final Thread acceptor;
    private final ThreadPoolExecutor worker;
    private final Set<SSLSocket> clients = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closeNotified = new AtomicBoolean(false);
    private volatile boolean closed;
    private final Supplier<ObjectNode> discoveryPayload;
    private final Runnable onClosed;
    public PeerServer(String bind, int port, SSLContext context, String token,
                      Supplier<Function<JsonNode, ObjectNode>> handlers) throws IOException {
        this(bind, port, context, token, handlers, null, null);
    }
    public PeerServer(String bind, int port, SSLContext context, String token,
                      Supplier<Function<JsonNode, ObjectNode>> handlers,
                      Supplier<ObjectNode> discoveryPayload) throws IOException {
        this(bind, port, context, token, handlers, discoveryPayload, null);
    }
    public PeerServer(String bind, int port, SSLContext context, String token,
                      Supplier<Function<JsonNode, ObjectNode>> handlers,
                      Supplier<ObjectNode> discoveryPayload,
                      Runnable onClosed) throws IOException {
        if (token == null || !token.matches("[A-Fa-f0-9]{64}")) throw new IllegalArgumentException("Invalid listener token.");
        this.discoveryPayload = discoveryPayload;
        this.onClosed = onClosed;
        server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        server.setReuseAddress(true);
        server.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        server.bind(new InetSocketAddress(bind, port), 16);
        worker = new ThreadPoolExecutor(2, 8, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), runnable -> {
            Thread thread = new Thread(runnable, "peer-session"); thread.setDaemon(true); return thread;
        });
        byte[] secret = token.getBytes(StandardCharsets.UTF_8);
        acceptor = new Thread(() -> {
            int consecutiveErrors = 0;
            try {
                while (!closed && !server.isClosed()) {
                    try {
                        SSLSocket socket = (SSLSocket) server.accept();
                        consecutiveErrors = 0;
                        socket.setSoTimeout(10_000);
                        socket.setKeepAlive(true);
                        clients.add(socket);
                        try { worker.execute(() -> serve(socket, secret, handlers)); }
                        catch (RejectedExecutionException busy) { clients.remove(socket); socket.close(); }
                    } catch (IOException e) {
                        if (closed || server.isClosed()) {
                            break;
                        }
                        if (++consecutiveErrors >= MAX_CONSECUTIVE_ACCEPT_ERRORS) {
                            break;
                        }
                        try {
                            Thread.sleep(50L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } finally {
                if (!closed) {
                    close();
                }
            }
        }, "peer-accept");
        acceptor.setDaemon(true); acceptor.start();
    }
    public int port() { return server.getLocalPort(); }
    public boolean isClosed() { return closed || server.isClosed(); }
    static InetAddress currentRemoteAddress() { return CURRENT_REMOTE_ADDRESS.get(); }
    static boolean emitIntermediateFrame(ObjectNode frame) throws IOException {
        FrameEmitter emitter = CURRENT_FRAME_EMITTER.get();
        if (emitter == null) return false;
        emitter.emit(frame);
        return true;
    }
    private void serve(SSLSocket socket, byte[] secret, Supplier<Function<JsonNode, ObjectNode>> handlers) {
        try (socket) {
            socket.startHandshake();
            InputStream input = new BufferedInputStream(PeerConnection.limitedInput(socket.getInputStream()));
            OutputStream output = socket.getOutputStream();
            String first = PeerConnection.readLine(input, 4096);
            if (first == null) return;
            JsonNode auth = SyncProtocol.mapper().readTree(first);
            if (auth != null && "discover".equals(auth.path("op").asText()) && auth.path("id").asInt(-1) == 0) {
                if (discoveryPayload == null) {
                    send(output, SyncProtocol.error(0,
                            "Auto-discovery is disabled on this peer listener. Pass --fingerprint and --token-file explicitly, or restart listener with broadcast enabled."));
                } else {
                    ObjectNode payload = discoveryPayload.get();
                    payload.put("ok", true).put("id", 0);
                    send(output, payload);
                }
                return;
            }
            boolean allowed = auth != null && "auth".equals(auth.path("op").asText()) && auth.path("id").asInt(-1) == 0
                    && auth.path("token").isTextual()
                    && MessageDigest.isEqual(secret, auth.path("token").asText().getBytes(StandardCharsets.UTF_8));
            send(output, allowed ? SyncProtocol.ok(0) : SyncProtocol.error(0, "Authentication rejected."));
            if (!allowed) return;
            socket.setSoTimeout(300_000);
            // No inventory scans/handler construction until authentication has succeeded.
            CURRENT_REMOTE_ADDRESS.set(socket.getInetAddress());
            CURRENT_FRAME_EMITTER.set(frame -> send(output, frame));
            Function<JsonNode, ObjectNode> handler = handlers.get();
            try {
                for (int count = 0; count < 10_000; count++) {
                    String line = PeerConnection.readLine(input); if (line == null) return;
                    JsonNode request = SyncProtocol.mapper().readTree(line);
                    if (request == null || !request.isObject() || !request.path("id").isIntegralNumber() || !request.path("id").canConvertToInt()) return;
                    send(output, handler.apply(request));
                }
            } finally {
                CURRENT_FRAME_EMITTER.remove();
                CURRENT_REMOTE_ADDRESS.remove();
                if (handler instanceof AutoCloseable closeable) {
                    try { closeable.close(); } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) {
            // Never log credentials, payloads, or backend output on a network parsing failure.
        } finally { clients.remove(socket); }
    }
    private static void send(OutputStream output, ObjectNode response) throws IOException {
        byte[] bytes = (SyncProtocol.toLine(response) + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > PeerConnection.MAX_LINE) throw new IOException("Peer response too large.");
        output.write(bytes); output.flush();
    }
    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        for (SSLSocket client : clients) try { client.close(); } catch (IOException ignored) { }
        worker.shutdownNow();
        if (onClosed != null && closeNotified.compareAndSet(false, true)) {
            try { onClosed.run(); } catch (RuntimeException ignored) { }
        }
    }
}
