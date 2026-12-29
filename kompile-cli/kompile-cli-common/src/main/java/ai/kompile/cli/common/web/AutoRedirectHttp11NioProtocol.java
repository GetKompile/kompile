/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.web;

import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.juli.logging.Log;
import org.apache.juli.logging.LogFactory;
import org.apache.tomcat.util.ExceptionUtils;
import org.apache.tomcat.util.collections.SynchronizedStack;
import org.apache.tomcat.util.net.NioChannel;
import org.apache.tomcat.util.net.NioEndpoint;
import org.apache.tomcat.util.net.SecureNioChannel;
import org.apache.tomcat.util.net.SocketBufferHandler;
import org.apache.tomcat.util.net.TLSClientHelloExtractor;
import org.apache.tomcat.util.net.TLSClientHelloExtractor.ExtractorResult;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Embedded Tomcat NIO protocol handler that automatically upgrades plain-HTTP requests arriving on
 * an HTTPS port with {@code 308 Permanent Redirect} to {@code https://<Host><target>}, instead of
 * Tomcat's default {@code 400 Bad Request: This combination of host and port requires TLS.}
 *
 * <p>Real TLS connections (starting with a TLS ClientHello) delegate immediately to standard
 * {@link SecureNioChannel#handshake(boolean, boolean)} with zero proxy hops or extra threads.</p>
 */
public class AutoRedirectHttp11NioProtocol extends Http11NioProtocol {

    public AutoRedirectHttp11NioProtocol() {
        super(new AutoRedirectNioEndpoint());
    }

    public void setCanonicalHttpsHost(String canonicalHttpsHost) {
        if (getEndpoint() instanceof AutoRedirectNioEndpoint ep) {
            ep.setCanonicalHttpsHost(canonicalHttpsHost);
        }
    }

    public String getCanonicalHttpsHost() {
        return getEndpoint() instanceof AutoRedirectNioEndpoint ep ? ep.getCanonicalHttpsHost() : null;
    }

    static final class AutoRedirectNioEndpoint extends NioEndpoint {

        private static final Log LOG = LogFactory.getLog(AutoRedirectNioEndpoint.class);
        private volatile String canonicalHttpsHost;

        void setCanonicalHttpsHost(String canonicalHttpsHost) {
            this.canonicalHttpsHost = canonicalHttpsHost == null ? null : canonicalHttpsHost.trim();
        }

        String getCanonicalHttpsHost() {
            return canonicalHttpsHost;
        }

        @Override
        protected boolean setSocketOptions(SocketChannel socket) {
            NioSocketWrapper socketWrapper = null;
            try {
                NioChannel channel = null;
                SynchronizedStack<NioChannel> stack = getNioChannels();
                if (stack != null) {
                    channel = stack.pop();
                }
                if (channel == null) {
                    SocketBufferHandler bufhandler = new SocketBufferHandler(
                            socketProperties.getAppReadBufSize(),
                            socketProperties.getAppWriteBufSize(),
                            socketProperties.getDirectBuffer());
                    if (isSSLEnabled()) {
                        channel = new AutoRedirectSecureNioChannel(bufhandler, this);
                    } else {
                        channel = new NioChannel(bufhandler);
                    }
                }
                NioSocketWrapper newWrapper = new NioSocketWrapper(channel, this);
                channel.reset(socket, newWrapper);
                connections.put(socket, newWrapper);
                socketWrapper = newWrapper;

                socket.configureBlocking(false);
                if (getUnixDomainSocketPath() == null) {
                    socketProperties.setProperties(socket.socket());
                }

                socketWrapper.setReadTimeout(getConnectionTimeout());
                socketWrapper.setWriteTimeout(getConnectionTimeout());
                socketWrapper.setKeepAliveLeft(getMaxKeepAliveRequests());
                getPoller().register(socketWrapper);
                return true;
            } catch (Throwable t) {
                ExceptionUtils.handleThrowable(t);
                try {
                    LOG.error("Error configuring accepted socket options", t);
                } catch (Throwable tt) {
                    ExceptionUtils.handleThrowable(tt);
                }
                if (socketWrapper == null) {
                    destroySocket(socket);
                }
            }
            return false;
        }
    }

    static final class AutoRedirectSecureNioChannel extends SecureNioChannel {

        private static final int MAX_PLAINTEXT_HEADER_BYTES = 8192;
        private final AutoRedirectNioEndpoint redirectEndpoint;
        private boolean readingPlaintextHttp;
        private boolean redirectPendingFlush;

        AutoRedirectSecureNioChannel(SocketBufferHandler bufHandler, AutoRedirectNioEndpoint endpoint) {
            super(bufHandler, endpoint);
            this.redirectEndpoint = endpoint;
        }

        @Override
        public void reset(SocketChannel channel, NioEndpoint.NioSocketWrapper socketWrapper) throws IOException {
            this.readingPlaintextHttp = false;
            this.redirectPendingFlush = false;
            super.reset(channel, socketWrapper);
        }

        @Override
        public void free() {
            this.readingPlaintextHttp = false;
            this.redirectPendingFlush = false;
            super.free();
        }

        @Override
        public int handshake(boolean read, boolean write) throws IOException {
            if (handshakeComplete || sniComplete) {
                return super.handshake(read, write);
            }
            if (redirectPendingFlush) {
                if (!flush(netOutBuffer)) {
                    return SelectionKey.OP_WRITE;
                }
                redirectPendingFlush = false;
                return -1;
            }

            int bytesRead = sc.read(netInBuffer);
            if (bytesRead == -1) {
                if (readingPlaintextHttp && netInBuffer.position() > 0) {
                    return emitHttpsRedirect();
                }
                return -1;
            }

            if (!readingPlaintextHttp) {
                if (netInBuffer.position() == 0) {
                    return SelectionKey.OP_READ;
                }
                TLSClientHelloExtractor extractor = new TLSClientHelloExtractor(netInBuffer);
                ExtractorResult result = extractor.getResult();
                if (result == ExtractorResult.NON_SECURE) {
                    readingPlaintextHttp = true;
                } else if (result == ExtractorResult.NEED_READ) {
                    return SelectionKey.OP_READ;
                } else {
                    return super.handshake(read, write);
                }
            }

            if (hasCompleteHttpHeaders(netInBuffer)
                    || netInBuffer.position() >= MAX_PLAINTEXT_HEADER_BYTES
                    || !netInBuffer.hasRemaining()) {
                return emitHttpsRedirect();
            }
            return SelectionKey.OP_READ;
        }

        private int emitHttpsRedirect() throws IOException {
            int len = Math.min(netInBuffer.position(), MAX_PLAINTEXT_HEADER_BYTES);
            byte[] raw = new byte[len];
            int savedPos = netInBuffer.position();
            int savedLimit = netInBuffer.limit();
            try {
                netInBuffer.position(0);
                netInBuffer.limit(len);
                netInBuffer.get(raw, 0, len);
            } finally {
                netInBuffer.limit(savedLimit);
                netInBuffer.position(savedPos);
            }

            int localPort = -1;
            String fallbackHost = "localhost";
            try {
                SocketAddress localAddr = sc.getLocalAddress();
                if (localAddr instanceof InetSocketAddress isa) {
                    localPort = isa.getPort();
                    InetAddress addr = isa.getAddress();
                    if (addr != null && !addr.isAnyLocalAddress()) {
                        fallbackHost = addr.getHostAddress();
                    }
                }
            } catch (IOException ignored) {
                // Keep default fallbackHost/localPort
            }

            String canonicalHost = redirectEndpoint.getCanonicalHttpsHost();
            byte[] response = buildHttpsRedirectResponse(raw, len, localPort, fallbackHost, canonicalHost);
            netOutBuffer.clear();
            if (response.length > netOutBuffer.capacity()) {
                // Truncate location gracefully rather than overflowing output buffer
                byte[] minimal = buildHttpsRedirectResponse(new byte[0], 0, localPort, fallbackHost, canonicalHost);
                netOutBuffer.put(minimal, 0, Math.min(minimal.length, netOutBuffer.capacity()));
            } else {
                netOutBuffer.put(response);
            }
            netOutBuffer.flip();
            if (!flush(netOutBuffer)) {
                redirectPendingFlush = true;
                return SelectionKey.OP_WRITE;
            }
            return -1;
        }
    }

    static boolean hasCompleteHttpHeaders(ByteBuffer buffer) {
        int len = buffer.position();
        if (len < 2) {
            return false;
        }
        for (int i = 0; i + 1 < len; i++) {
            byte b0 = buffer.get(i);
            byte b1 = buffer.get(i + 1);
            if (b0 == '\n' && b1 == '\n') {
                return true;
            }
            if (i + 3 < len
                    && b0 == '\r'
                    && b1 == '\n'
                    && buffer.get(i + 2) == '\r'
                    && buffer.get(i + 3) == '\n') {
                return true;
            }
        }
        return false;
    }

    static byte[] buildHttpsRedirectResponse(byte[] raw, int len, int localPort, String fallbackHost) {
        return buildHttpsRedirectResponse(raw, len, localPort, fallbackHost, null);
    }

    /**
     * Parses a plaintext HTTP request buffer and builds an RFC-compliant {@code 308 Permanent Redirect}
     * response pointing to the equivalent {@code https://} URL. When {@code canonicalHttpsHost} is
     * configured and the client connected using a raw non-loopback IP address (e.g. {@code 192.168.1.194}),
     * redirects directly to {@code https://<canonicalHttpsHost>[:port]} so the browser hits the
     * trusted Let's Encrypt certificate hostname with zero warnings.
     */
    static byte[] buildHttpsRedirectResponse(
            byte[] raw,
            int len,
            int localPort,
            String fallbackHost,
            String canonicalHttpsHost) {
        String text = (raw == null || len <= 0)
                ? ""
                : new String(raw, 0, Math.min(len, raw.length), StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r?\n");

        String target = "/";
        if (lines.length > 0 && !lines[0].isBlank()) {
            String[] parts = lines[0].trim().split(" ");
            if (parts.length >= 2 && !parts[1].isBlank()) {
                target = sanitizeTarget(parts[1]);
            }
        }

        String hostHeader = null;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && "host".equalsIgnoreCase(line.substring(0, colon).trim())) {
                hostHeader = sanitizeHeaderValue(line.substring(colon + 1).trim());
                break;
            }
        }

        String authority = resolveAuthority(hostHeader, localPort, fallbackHost, canonicalHttpsHost);
        String location = "https://" + authority + target;
        String response = "HTTP/1.1 308 Permanent Redirect\r\n"
                + "Location: " + location + "\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n"
                + "Cache-Control: no-store\r\n"
                + "\r\n";
        return response.getBytes(StandardCharsets.UTF_8);
    }

    private static String resolveAuthority(
            String hostHeader,
            int localPort,
            String fallbackHost,
            String canonicalHttpsHost) {
        String host = (hostHeader != null && !hostHeader.isBlank())
                ? hostHeader
                : sanitizeHeaderValue(fallbackHost == null || fallbackHost.isBlank() ? "localhost" : fallbackHost);

        String bareHost = extractHostWithoutPort(host);
        String cleanCanonical = sanitizeHeaderValue(canonicalHttpsHost);
        if (!cleanCanonical.isEmpty() && isNonLoopbackIpLiteral(bareHost)) {
            host = cleanCanonical;
            if (localPort > 0 && localPort != 443) {
                return host + ":" + localPort;
            }
            return host;
        }

        boolean isIpv6Bracketed = host.startsWith("[");
        boolean hasPort;
        if (isIpv6Bracketed) {
            int closeBracket = host.indexOf(']');
            hasPort = closeBracket > 0 && closeBracket + 1 < host.length() && host.charAt(closeBracket + 1) == ':';
        } else {
            int firstColon = host.indexOf(':');
            int lastColon = host.lastIndexOf(':');
            if (firstColon >= 0 && firstColon != lastColon) {
                // Bare IPv6 literal from fallbackHost
                host = "[" + host + "]";
                hasPort = false;
            } else {
                hasPort = firstColon >= 0;
            }
        }

        if (hasPort && host.endsWith(":443")) {
            return host.substring(0, host.length() - 4);
        }
        if (!hasPort && localPort > 0 && localPort != 443) {
            return host + ":" + localPort;
        }
        return host;
    }

    static String extractHostWithoutPort(String authority) {
        if (authority == null || authority.isBlank()) {
            return "";
        }
        String trimmed = authority.trim();
        if (trimmed.startsWith("[")) {
            int end = trimmed.indexOf(']');
            return end > 0 ? trimmed.substring(1, end) : trimmed;
        }
        int firstColon = trimmed.indexOf(':');
        int lastColon = trimmed.lastIndexOf(':');
        if (firstColon >= 0 && firstColon == lastColon) {
            return trimmed.substring(0, firstColon);
        }
        return trimmed;
    }

    static boolean isNonLoopbackIpLiteral(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(lower) || "127.0.0.1".equals(lower) || "::1".equals(lower)
                || "0:0:0:0:0:0:0:1".equals(lower)) {
            return false;
        }
        // IPv4 literal check (digits and dots only, 4 parts)
        String[] parts = lower.split("\\.");
        if (parts.length == 4) {
            boolean allNumeric = true;
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3) {
                    allNumeric = false;
                    break;
                }
                for (int i = 0; i < p.length(); i++) {
                    if (!Character.isDigit(p.charAt(i))) {
                        allNumeric = false;
                        break;
                    }
                }
                if (!allNumeric) break;
            }
            if (allNumeric) {
                return true;
            }
        }
        // Non-loopback IPv6 literal
        return lower.contains(":");
    }

    private static String sanitizeTarget(String rawTarget) {
        String cleaned = sanitizeHeaderValue(rawTarget);
        if (cleaned.isEmpty()) {
            return "/";
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            int schemeEnd = cleaned.indexOf("://") + 3;
            int slash = cleaned.indexOf('/', schemeEnd);
            cleaned = slash >= 0 ? cleaned.substring(slash) : "/";
        }
        if (!cleaned.startsWith("/")) {
            cleaned = "/" + cleaned;
        }
        // Prevent protocol-relative open redirects like //evil.com
        while (cleaned.startsWith("//")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned;
    }

    private static String sanitizeHeaderValue(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 0x21 && c <= 0x7E) {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
