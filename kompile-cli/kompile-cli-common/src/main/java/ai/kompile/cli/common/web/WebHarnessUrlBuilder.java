/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.common.web;

import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * Shared builder for unambiguous, network-routable Kompile Web Harness deep links
 * ({@code http://<fqdn-or-ip>:<port>/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=...}).
 */
public final class WebHarnessUrlBuilder {

    private WebHarnessUrlBuilder() {
    }

    public static String buildChatUrl(
            Path kompileHome,
            String peerHost,
            String sessionId,
            Path workingDir,
            String title) {
        String origin = resolveWebOrigin(kompileHome, peerHost);
        StringBuilder sb = new StringBuilder();
        sb.append(origin)
                .append("/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=")
                .append(urlEncode(sessionId));
        if (workingDir != null) {
            sb.append("&workingDirectory=").append(urlEncode(workingDir.toAbsolutePath().normalize().toString()));
        }
        if (title != null && !title.isBlank()) {
            sb.append("&title=").append(urlEncode(title));
        }
        return sb.toString();
    }

    /**
     * Builds a canonical, shareable chat-ID web harness URL:
     * {@code http://<host>:<port>/#/chat/<chatId>[?peer=<peer>&source=<source>]}.
     */
    public static String buildChatByIdUrl(
            Path kompileHome,
            String peerHost,
            String chatId,
            String peer,
            String source) {
        String origin = resolveWebOrigin(kompileHome, peerHost);
        String cleanId = chatId == null ? "" : chatId.trim();
        StringBuilder sb = new StringBuilder();
        sb.append(origin).append("/#/chat/").append(urlEncodePathSegment(cleanId));
        appendPeerQuery(sb, peer, source);
        return sb.toString();
    }

    /**
     * Builds a canonical public read-only share URL for a chat snapshot:
     * {@code http://<host>:<port>/share/<shareId>}.
     */
    public static String buildPublicShareUrl(Path kompileHome, String peerHost, String shareId) {
        String origin = resolveWebOrigin(kompileHome, peerHost);
        String cleanId = shareId == null ? "" : shareId.trim();
        return origin + "/share/" + urlEncodePathSegment(cleanId);
    }

    /**
     * Builds a canonical native mobile/desktop deep link for a chat ID:
     * {@code kompile://chat/<chatId>[?peer=<peer>&source=<source>]}.
     */
    public static String buildMobileDeepLink(String chatId, String peer, String source) {
        String cleanId = chatId == null ? "" : chatId.trim();
        StringBuilder sb = new StringBuilder();
        sb.append("kompile://chat/").append(urlEncodePathSegment(cleanId));
        appendPeerQuery(sb, peer, source);
        return sb.toString();
    }

    private static void appendPeerQuery(StringBuilder sb, String peer, String source) {
        String cleanPeer = blankToNull(peer);
        String cleanSource = blankToNull(source);
        boolean hasQuery = false;
        if (cleanPeer != null && !"local".equalsIgnoreCase(cleanPeer)) {
            sb.append("?peer=").append(urlEncode(cleanPeer));
            hasQuery = true;
        }
        if (cleanSource != null && !"kompile".equalsIgnoreCase(cleanSource)) {
            sb.append(hasQuery ? "&source=" : "?source=").append(urlEncode(cleanSource));
        }
    }

    private static String resolveWebOrigin(Path kompileHome, String peerHost) {
        String explicitBaseUrl = firstNonBlank(
                System.getenv("KOMPILE_KOURIER_WEB_URL"),
                System.getenv("KOMPILE_PUBLIC_WEB_URL"));
        if (explicitBaseUrl != null && (explicitBaseUrl.startsWith("http://") || explicitBaseUrl.startsWith("https://"))) {
            return explicitBaseUrl.replaceAll("/+$", "");
        }
        String host = resolveRoutableWebHost(kompileHome, peerHost);
        int port = 8081;
        try {
            if (kompileHome != null) {
                List<InstanceInfo> live = InstanceRegistry.listLive(kompileHome);
                for (InstanceInfo info : live) {
                    if (info == null) continue;
                    String type = info.getType() == null ? "" : info.getType().toLowerCase(Locale.ROOT);
                    if (("chat".equals(type) || type.contains("chat-harness")) && info.getPort() > 0) {
                        port = info.getPort();
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // Primary :8081 serves plain HTTP directly with zero TLS cert mismatches on LAN/Tailscale hosts.
        String formattedHost = (host.contains(":") && !host.startsWith("[")) ? "[" + host + "]" : host;
        return "http://" + formattedHost + ':' + port;
    }

    private static String urlEncodePathSegment(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Resolves an unambiguous, network-routable host for Web Harness links — avoiding bare
     * single-label Linux hostnames (like {@code fedora}) that fail DNS resolution from phones
     * or other machines.
     */
    public static String resolveRoutableWebHost(Path kompileHome, String explicitHost) {
        String cleanExplicit = blankToNull(explicitHost);
        if (isUnambiguousHost(cleanExplicit)) {
            return cleanExplicit;
        }
        String fallbackIp = null;
        if (kompileHome != null) {
            try {
                WebTlsKeystoreManager.TlsStatus tls = WebTlsKeystoreManager.inspectStatus(kompileHome, false);
                if (tls != null) {
                    if (isUnambiguousDns(tls.tailscaleDns())) {
                        return tls.tailscaleDns().trim();
                    }
                    if (tls.leafSans() != null) {
                        String bestFqdn = null;
                        for (String san : tls.leafSans()) {
                            if (san == null) continue;
                            String trimmed = san.trim();
                            if (trimmed.startsWith("DNS:")) {
                                String dns = trimmed.substring(4).trim();
                                if (dns.endsWith(".ts.net")) {
                                    return dns;
                                }
                                if (bestFqdn == null && isUnambiguousDns(dns)) {
                                    bestFqdn = dns;
                                }
                            } else if (trimmed.startsWith("IP:")) {
                                String ip = trimmed.substring(3).trim();
                                if (isPreferredRoutableIpv4(ip)) {
                                    fallbackIp = pickBetterIpv4(fallbackIp, ip);
                                }
                            }
                        }
                        if (bestFqdn != null) {
                            return bestFqdn;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (fallbackIp != null) {
            return fallbackIp;
        }
        String ifaceIp = detectLocalRoutableIpv4();
        return ifaceIp != null ? ifaceIp : "localhost";
    }

    private static boolean isUnambiguousHost(String host) {
        if (host == null || host.isBlank()) return false;
        if ("localhost".equalsIgnoreCase(host)) return false;
        return host.contains(".") || host.contains(":");
    }

    private static boolean isUnambiguousDns(String dns) {
        if (dns == null || dns.isBlank()) return false;
        String lower = dns.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(lower) || lower.endsWith(".local")) return false;
        return lower.contains(".") && !lower.startsWith("*");
    }

    private static boolean isPreferredRoutableIpv4(String ip) {
        if (ip == null || !ip.contains(".") || ip.startsWith("127.") || ip.startsWith("169.254.") || "0.0.0.0".equals(ip)) {
            return false;
        }
        return true;
    }

    private static String pickBetterIpv4(String current, String candidate) {
        if (candidate == null) return current;
        if (current == null) return candidate;
        return ipv4Priority(candidate) < ipv4Priority(current) ? candidate : current;
    }

    private static int ipv4Priority(String ip) {
        if (isTailscaleIpv4(ip)) return 0;
        if (ip.startsWith("192.168.")) return 1;
        if (ip.startsWith("10.")) return 2;
        if (ip.startsWith("172.")) return 4;
        return 3;
    }

    private static boolean isTailscaleIpv4(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static String detectLocalRoutableIpv4() {
        String best = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                String name = iface.getName() == null ? "" : iface.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("docker") || name.startsWith("br-") || name.startsWith("veth") || name.startsWith("virbr")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (isPreferredRoutableIpv4(ip)) {
                            best = pickBetterIpv4(best, ip);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return best;
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            String clean = blankToNull(v);
            if (clean != null) return clean;
        }
        return null;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
