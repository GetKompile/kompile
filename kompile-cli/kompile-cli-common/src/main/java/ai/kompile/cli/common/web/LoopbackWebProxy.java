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

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight pure-Java loopback reverse proxy bound strictly to {@code 127.0.0.1} that exposes
 * any remote LAN or Tailscale Kompile web harness at {@code http://localhost:<port>} or
 * {@code http://<peer>.localhost:<port>}.
 *
 * <p>Every modern browser (Chrome, Firefox, Safari, Edge) hardcodes {@code http://localhost} and
 * {@code http://*.localhost} as a full W3C Secure Context, giving instant WebGPU
 * ({@code navigator.gpu}), OPFS, WebSockets, SSE, and Range byte streaming with zero TLS
 * certificate installation or browser warnings.</p>
 *
 * <p>Automatically detects whether the remote upstream port speaks plain HTTP or HTTPS and handles
 * both transparently (including trusting local Kompile certificates on the upstream TLS hop).</p>
 */
public final class LoopbackWebProxy implements Closeable {

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int PROBE_TIMEOUT_MS = 3_000;
    private static final int STREAM_BUF_BYTES = 32 * 1024;

    private final String upstreamHost;
    private final int upstreamPort;
    private final UpstreamScheme schemeMode;
    private final ServerSocket serverSocket;
    private final SSLSocketFactory sslSocketFactory;
    private final ExecutorService executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Boolean detectedTls;
    private Thread acceptThread;

    public enum UpstreamScheme {
        AUTO,
        HTTP,
        HTTPS
    }

    public LoopbackWebProxy(String upstreamHost, int upstreamPort, UpstreamScheme schemeMode, int localPort)
            throws IOException {
        if (upstreamHost == null || upstreamHost.isBlank()) {
            throw new IllegalArgumentException("upstreamHost must not be blank");
        }
        if (upstreamPort <= 0 || upstreamPort > 65_535) {
            throw new IllegalArgumentException("upstreamPort out of range: " + upstreamPort);
        }
        this.upstreamHost = upstreamHost.trim();
        this.upstreamPort = upstreamPort;
        this.schemeMode = Objects.requireNonNull(schemeMode, "schemeMode");
        this.sslSocketFactory = createPermissiveLocalTlsFactory();
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), Math.max(0, localPort)));
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kompile-loopback-proxy");
            t.setDaemon(true);
            return t;
        });
    }

    public int localPort() {
        return serverSocket.getLocalPort();
    }

    public String upstreamHost() {
        return upstreamHost;
    }

    public int upstreamPort() {
        return upstreamPort;
    }

    public boolean isUpstreamTls() {
        if (schemeMode == UpstreamScheme.HTTPS) {
            return true;
        }
        if (schemeMode == UpstreamScheme.HTTP) {
            return false;
        }
        Boolean cached = detectedTls;
        if (cached != null) {
            return cached;
        }
        boolean probed = probeUpstreamTls();
        detectedTls = probed;
        return probed;
    }

    /** Start accepting local browser connections in a background daemon thread. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        acceptThread = new Thread(this::acceptLoop, "kompile-loopback-proxy-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @Override
    public void close() throws IOException {
        running.set(false);
        try {
            serverSocket.close();
        } finally {
            executor.shutdownNow();
        }
    }

    private void acceptLoop() {
        while (running.get() && !serverSocket.isClosed()) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                executor.submit(() -> handleClient(client));
            } catch (IOException e) {
                if (!running.get() || serverSocket.isClosed()) {
                    break;
                }
            }
        }
    }

    private void handleClient(Socket client) {
        try (Socket c = client;
             Socket upstream = openUpstreamSocket()) {
            upstream.setTcpNoDelay(true);
            BufferedInputStream clientIn = new BufferedInputStream(c.getInputStream(), STREAM_BUF_BYTES);
            OutputStream clientOut = c.getOutputStream();
            InputStream upIn = upstream.getInputStream();
            OutputStream upOut = upstream.getOutputStream();

            // Rewrite the first HTTP request's Host header to match upstream (for virtual-host/CORS parity)
            // while keeping full bidirectional streaming for keep-alive, SSE, Range, and WebSocket upgrades.
            byte[] headerBlock = readHttpHeaderBlock(clientIn);
            if (headerBlock == null || headerBlock.length == 0) {
                return;
            }
            byte[] rewritten = rewriteRequestHeaders(headerBlock, upstreamHost, upstreamPort);
            upOut.write(rewritten);
            upOut.flush();

            Thread upstreamToClient = new Thread(() -> pipeStream(upIn, clientOut, c), "kompile-proxy-down");
            upstreamToClient.setDaemon(true);
            upstreamToClient.start();

            pipeStream(clientIn, upOut, upstream);
            upstreamToClient.join(5_000);
        } catch (Exception ignored) {
            // Connection closed or upstream unreachable; client sees clean EOF/reset.
        }
    }

    private Socket openUpstreamSocket() throws IOException {
        boolean useTls = isUpstreamTls();
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS);
        if (!useTls) {
            return raw;
        }
        SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket(raw, upstreamHost, upstreamPort, true);
        ssl.setUseClientMode(true);
        ssl.startHandshake();
        return ssl;
    }

    private boolean probeUpstreamTls() {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(upstreamHost, upstreamPort), PROBE_TIMEOUT_MS);
            raw.setSoTimeout(PROBE_TIMEOUT_MS);
            try (SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket(raw, upstreamHost, upstreamPort, true)) {
                ssl.setUseClientMode(true);
                ssl.setSoTimeout(PROBE_TIMEOUT_MS);
                ssl.startHandshake();
                return true;
            }
        } catch (IOException ignored) {
            return false;
        }
    }

    private static void pipeStream(InputStream in, OutputStream out, Socket targetToShutdown) {
        byte[] buf = new byte[STREAM_BUF_BYTES];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
            // Normal close on EOF or peer reset.
        } finally {
            try {
                if (!(targetToShutdown instanceof SSLSocket) && !targetToShutdown.isClosed()) {
                    targetToShutdown.shutdownOutput();
                }
            } catch (IOException ignored) {
                // Ignore shutdown race.
            }
        }
    }

    private static byte[] readHttpHeaderBlock(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        int state = 0;
        while (out.size() < 64 * 1024) {
            int b;
            try {
                b = in.read();
            } catch (SocketTimeoutException e) {
                break;
            }
            if (b == -1) {
                break;
            }
            out.write(b);
            if (state == 0 && b == '\r') {
                state = 1;
            } else if (state == 1 && b == '\n') {
                state = 2;
            } else if (state == 2 && b == '\r') {
                state = 3;
            } else if (state == 3 && b == '\n') {
                break;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        return out.toByteArray();
    }

    static byte[] rewriteRequestHeaders(byte[] rawHeader, String upstreamHost, int upstreamPort) {
        String text = new String(rawHeader, StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n", -1);
        if (lines.length == 0) {
            return rawHeader;
        }
        String formattedHost = upstreamHost.contains(":") && !upstreamHost.startsWith("[")
                ? "[" + upstreamHost + "]" : upstreamHost;
        String hostValue = (upstreamPort == 80 || upstreamPort == 443)
                ? formattedHost : (formattedHost + ":" + upstreamPort);

        List<String> outLines = new ArrayList<>(lines.length);
        outLines.add(lines[0]);
        boolean sawHost = false;
        boolean sawConnection = false;
        boolean isUpgrade = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                if (!sawHost) {
                    outLines.add("Host: " + hostValue);
                }
                if (!sawConnection && !isUpgrade) {
                    outLines.add("Connection: close");
                }
                outLines.add("");
                for (int j = i + 1; j < lines.length; j++) {
                    outLines.add(lines[j]);
                }
                break;
            }
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("host:")) {
                outLines.add("Host: " + hostValue);
                sawHost = true;
            } else if (lower.startsWith("upgrade:")) {
                isUpgrade = true;
                outLines.add(line);
            } else if (lower.startsWith("connection:")) {
                sawConnection = true;
                if (lower.contains("upgrade")) {
                    isUpgrade = true;
                    outLines.add(line);
                } else {
                    outLines.add("Connection: close");
                }
            } else {
                outLines.add(line);
            }
        }
        return String.join("\r\n", outLines).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static SSLSocketFactory createPermissiveLocalTlsFactory() throws IOException {
        try {
            TrustManager[] trustAll = new TrustManager[]{
                    new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, trustAll, new SecureRandom());
            return ctx.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to initialize TLS socket factory for loopback proxy", e);
        }
    }

    /** Sanitize a peer or hostname into a valid RFC 6761 {@code <label>.localhost} DNS label. */
    public static String toLocalhostLabel(String name) {
        if (name == null || name.isBlank()) {
            return "kompile";
        }
        String base = name.trim().toLowerCase(Locale.ROOT);
        int dot = base.indexOf('.');
        if (dot > 0 && !Character.isDigit(base.charAt(0))) {
            base = base.substring(0, dot);
        }
        String sanitized = base.replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
        if (sanitized.isEmpty()) {
            return "kompile";
        }
        return sanitized.length() > 48 ? sanitized.substring(0, 48) : sanitized;
    }
}
