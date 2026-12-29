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
import org.apache.tomcat.util.net.SSLSupport;
import org.apache.tomcat.util.net.SecureNioChannel;
import org.apache.tomcat.util.net.SocketBufferHandler;
import org.apache.tomcat.util.net.TLSClientHelloExtractor;
import org.apache.tomcat.util.net.TLSClientHelloExtractor.ExtractorResult;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;

/**
 * Embedded Tomcat NIO protocol handler that transparently serves BOTH plain HTTP and TLS HTTPS
 * on the exact same TCP port with zero browser redirects and zero {@code ERR_SSL_PROTOCOL_ERROR} /
 * {@code SSL_ERROR_RX_RECORD_TOO_LONG} failures.
 *
 * <p>On the first bytes of each accepted TCP connection, {@link TLSClientHelloExtractor} inspects
 * whether the peer initiated a TLS handshake ({@code ClientHello}, record type {@code 0x16}):</p>
 * <ul>
 *   <li><b>TLS connection</b>: delegates straight to {@link SecureNioChannel#handshake(boolean, boolean)}
 *       and serves full HTTPS (with SNI and browser-trusted certificates) on the same port.</li>
 *   <li><b>Plain HTTP connection</b>: switches the channel into direct plaintext pass-through mode,
 *       drains the already-peeked header bytes into Tomcat's {@code Http11Processor}, and serves
 *       plain HTTP {@code 200 OK} with zero redirects.</li>
 * </ul>
 */
public class DualProtocolHttp11NioProtocol extends Http11NioProtocol {

    public DualProtocolHttp11NioProtocol() {
        super(new DualProtocolNioEndpoint());
    }

    static final class DualProtocolNioEndpoint extends NioEndpoint {

        private static final Log LOG = LogFactory.getLog(DualProtocolNioEndpoint.class);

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
                        channel = new DualProtocolSecureNioChannel(bufhandler, this);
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

    static final class DualProtocolSecureNioChannel extends SecureNioChannel {

        private boolean plaintextMode;
        private boolean plaintextPrefetched;

        DualProtocolSecureNioChannel(SocketBufferHandler bufHandler, NioEndpoint endpoint) {
            super(bufHandler, endpoint);
        }

        @Override
        public void reset(SocketChannel channel, NioEndpoint.NioSocketWrapper socketWrapper) throws IOException {
            this.plaintextMode = false;
            this.plaintextPrefetched = false;
            super.reset(channel, socketWrapper);
        }

        @Override
        public void free() {
            this.plaintextMode = false;
            this.plaintextPrefetched = false;
            super.free();
        }

        @Override
        public int handshake(boolean read, boolean write) throws IOException {
            if (handshakeComplete) {
                return 0;
            }
            if (sniComplete) {
                return super.handshake(read, write);
            }

            int bytesRead = sc.read(netInBuffer);
            if (bytesRead == -1 && netInBuffer.position() == 0) {
                return -1;
            }
            if (netInBuffer.position() == 0) {
                return SelectionKey.OP_READ;
            }

            TLSClientHelloExtractor extractor = new TLSClientHelloExtractor(netInBuffer);
            ExtractorResult result = extractor.getResult();
            if (result == ExtractorResult.NON_SECURE) {
                netInBuffer.flip();
                this.plaintextMode = true;
                this.plaintextPrefetched = netInBuffer.hasRemaining();
                this.handshakeComplete = true;
                this.sniComplete = true;
                return 0;
            }
            if (result == ExtractorResult.NEED_READ) {
                return bytesRead == -1 ? -1 : SelectionKey.OP_READ;
            }
            return super.handshake(read, write);
        }

        @Override
        public boolean isHandshakeComplete() {
            return plaintextMode || super.isHandshakeComplete();
        }

        @Override
        public boolean isClosing() {
            return plaintextMode ? closing : super.isClosing();
        }

        @Override
        public int getOutboundRemaining() {
            return plaintextMode ? 0 : super.getOutboundRemaining();
        }

        @Override
        public boolean flushOutbound() throws IOException {
            return plaintextMode ? false : super.flushOutbound();
        }

        @Override
        public SSLSupport getSSLSupport() {
            return plaintextMode ? null : super.getSSLSupport();
        }

        @Override
        public void rehandshake(long timeout) throws IOException {
            if (plaintextMode) {
                return;
            }
            super.rehandshake(timeout);
        }

        @Override
        public void close() throws IOException {
            if (plaintextMode) {
                if (closed) {
                    return;
                }
                closing = true;
                closed = true;
                plaintextPrefetched = false;
                if (sc != null) {
                    sc.close();
                }
                return;
            }
            super.close();
        }

        @Override
        public void close(boolean force) throws IOException {
            if (plaintextMode) {
                if (isOpen() || force) {
                    close();
                }
                return;
            }
            super.close(force);
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            if (!plaintextMode) {
                return super.read(dst);
            }
            if (closing || closed) {
                return -1;
            }
            int copied = drainPrefetched(dst);
            if (copied > 0) {
                return copied;
            }
            return sc.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            if (!plaintextMode) {
                return super.read(dsts, offset, length);
            }
            if (closing || closed) {
                return -1;
            }
            if (plaintextPrefetched) {
                long copied = 0;
                for (int i = offset; i < offset + length && netInBuffer.hasRemaining(); i++) {
                    copied += drainPrefetched(dsts[i]);
                }
                if (copied > 0) {
                    return copied;
                }
            }
            return sc.read(dsts, offset, length);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (!plaintextMode) {
                return super.write(src);
            }
            checkInterruptStatus();
            if (closing || closed) {
                throw new IOException("Channel is closed");
            }
            return sc.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            if (!plaintextMode) {
                return super.write(srcs, offset, length);
            }
            checkInterruptStatus();
            if (closing || closed) {
                throw new IOException("Channel is closed");
            }
            return sc.write(srcs, offset, length);
        }

        private int drainPrefetched(ByteBuffer dst) {
            if (!plaintextPrefetched || !netInBuffer.hasRemaining() || !dst.hasRemaining()) {
                if (plaintextPrefetched && !netInBuffer.hasRemaining()) {
                    netInBuffer.clear();
                    plaintextPrefetched = false;
                }
                return 0;
            }
            int toCopy = Math.min(netInBuffer.remaining(), dst.remaining());
            int savedLimit = netInBuffer.limit();
            netInBuffer.limit(netInBuffer.position() + toCopy);
            dst.put(netInBuffer);
            netInBuffer.limit(savedLimit);
            if (!netInBuffer.hasRemaining()) {
                netInBuffer.clear();
                plaintextPrefetched = false;
            }
            return toCopy;
        }
    }
}
