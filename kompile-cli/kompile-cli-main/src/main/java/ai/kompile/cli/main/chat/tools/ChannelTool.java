/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.channel.api.ChannelTestRequest;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.common.web.WebTlsKeystoreManager;
import ai.kompile.cli.main.auth.channel.ChannelControlPlaneClient;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/** Non-secret harness access to channel discovery, login, status, and allowlisted delivery. */
public final class ChannelTool implements CliTool {

    private final String baseUrl;
    private final ObjectMapper mapper;

    public ChannelTool() {
        this(null, JsonUtils.standardMapper());
    }

    public ChannelTool(String baseUrl, ObjectMapper mapper) {
        this.baseUrl = baseUrl;
        this.mapper = mapper == null ? JsonUtils.standardMapper() : mapper;
    }

    @Override
    public String id() {
        return "channel";
    }

    @Override
    public String description() {
        return "Manage non-secret conversational channel login and usage from the harness. "
                + "Actions: providers, auth, login, connections, status, send. Login never returns "
                + "tokens; send is restricted to targets explicitly allowlisted on a connection "
                + "whose operator enabled harness delivery.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode actions = properties.putObject("action").put("type", "string").putArray("enum");
        for (String action : new String[]{"providers", "auth", "login", "connections", "status", "send"}) {
            actions.add(action);
        }
        properties.putObject("provider").put("type", "string")
                .put("description", "Channel provider id for auth/login.");
        properties.putObject("name").put("type", "string")
                .put("description", "Named channel connection for status/send.");
        properties.putObject("target").put("type", "string")
                .put("description", "Preconfigured allowlisted target for send.");
        properties.putObject("subject").put("type", "string")
                .put("description", "Optional title/subject for email or titled channel deliveries. Auto-derived from Kourier/chat title or heading when omitted.");
        properties.putObject("title").put("type", "string")
                .put("description", "Alias for subject.");
        properties.putObject("message").put("type", "string")
                .put("description", "Message to deliver through the named connection.");
        properties.putObject("confirmed").put("type", "boolean")
                .put("description", "Required true for login or external delivery.");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "channel";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.NETWORK;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("").trim().toLowerCase();
        try {
            ChannelControlPlaneClient client = new ChannelControlPlaneClient(baseUrl);
            return switch (action) {
                case "providers" -> json("Channel providers", client.providers());
                case "auth" -> json("Channel auth", client.providerAuth(required(params, "provider")));
                case "login" -> login(client, params, context);
                case "connections" -> json("Channel connections", client.connections());
                case "status" -> json("Channel status", client.connection(required(params, "name")));
                case "send" -> send(client, params, context);
                default -> throw new ToolExecutionException(
                        "Unknown channel action: " + action
                                + ". Use providers, auth, login, connections, status, or send.");
            };
        } catch (ToolExecutionException error) {
            throw error;
        } catch (Exception error) {
            throw new ToolExecutionException(
                    "Channel " + (action.isEmpty() ? "operation" : action) + " failed: "
                            + safeMessage(error), error);
        }
    }

    private ToolResult login(
            ChannelControlPlaneClient client,
            JsonNode params,
            ToolContext context) throws Exception {
        requireConfirmation(params, "channel login");
        context.checkPermission("channel.login", "Start provider channel login");
        String provider = required(params, "provider");
        var auth = client.providerAuth(provider);
        if (!auth.loginSupported()) {
            return ToolResult.success("Channel login", auth.guidance());
        }
        var login = client.browserLogin();
        String instructions = "Open Agent Hub → Channels, enter this one-time web login code "
                + "(expires " + login.expiresAt() + "), complete the " + provider
                + " login there, then call channel action=auth again:\n" + login.code();
        if (context.getOutputConsumer() != null) {
            context.emitOutput(instructions);
            return ToolResult.success("Channel login", "user_action_required for " + provider);
        }
        return ToolResult.success("Channel login", instructions);
    }

    private ToolResult send(
            ChannelControlPlaneClient client,
            JsonNode params,
            ToolContext context) throws Exception {
        requireConfirmation(params, "external channel delivery");
        context.checkPermission("channel.send", "Send through a preconfigured channel target");
        String target = required(params, "target");
        String rawMessage = required(params, "message");
        String explicitSubject = firstNonBlank(
                params.path("subject").asText(null),
                params.path("title").asText(null));
        Path kompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        ChannelTestRequest enriched = enrichOutboundDelivery(target, explicitSubject, rawMessage, context, kompileHome);
        return json("Channel delivery", client.deliver(required(params, "name"), enriched));
    }

    static ChannelTestRequest enrichOutboundDelivery(
            String target,
            String explicitSubject,
            String rawMessage,
            ToolContext context,
            Path kompileHome) {
        String sessionId = context != null ? blankToNull(context.getSessionId()) : null;
        Path workingDir = context != null ? context.getWorkingDirectory() : null;
        String envPeerHost = blankToNull(System.getenv("KOMPILE_KOURIER_PEER_HOST"));
        String localLabel = blankToNull(KompileHomeIdentity.localHostname());
        String routableHost = resolveRoutableWebHost(kompileHome, envPeerHost);
        String scheduleTitle = blankToNull(System.getenv("KOMPILE_KOURIER_SCHEDULE_TITLE"));
        String scheduleId = blankToNull(System.getenv("KOMPILE_KOURIER_SCHEDULE_ID"));

        String transcriptTitle = readTranscriptTitle(kompileHome, sessionId);
        String chatTitle = firstNonBlank(scheduleTitle, transcriptTitle);
        boolean isKourierSession = (sessionId != null && sessionId.startsWith("kourier-"))
                || scheduleId != null
                || scheduleTitle != null;

        // 1. Resolve a clean, unambiguous subject/title instead of generic "Kompile message" or bare hostname
        String baseSubject = firstNonBlank(explicitSubject, chatTitle, extractHeading(rawMessage));
        String resolvedSubject = baseSubject;
        if (resolvedSubject != null && isKourierSession) {
            String lower = resolvedSubject.toLowerCase(Locale.ROOT);
            if (!lower.contains("kourier") && !resolvedSubject.startsWith("[")) {
                resolvedSubject = "[Kourier] " + resolvedSubject;
            }
        }
        if (resolvedSubject != null && resolvedSubject.length() > 160) {
            resolvedSubject = resolvedSubject.substring(0, 157) + "...";
        }

        // 2. Append unambiguous host address + clickable Markdown Web Harness reply link when tied to a chat session
        String finalMessage = rawMessage;
        if (sessionId != null && !alreadyHasReplyLink(rawMessage, sessionId)) {
            String replyUrl = buildWebHarnessReplyUrl(kompileHome, routableHost, sessionId, workingDir, chatTitle);
            StringBuilder footer = new StringBuilder();
            footer.append("\n\n---\n");
            footer.append("**Host:** `").append(routableHost).append("`");
            if (localLabel != null && !localLabel.equalsIgnoreCase(routableHost)) {
                footer.append(" (").append(localLabel).append(")");
            }
            footer.append(" · **Chat:** ");
            if (chatTitle != null) {
                footer.append(chatTitle).append(" (`").append(sessionId).append("`)");
            } else {
                footer.append('`').append(sessionId).append('`');
            }
            footer.append("\n[Open in Kompile Web Harness](").append(replyUrl).append(")");
            finalMessage = rawMessage.stripTrailing() + footer;
        }

        return new ChannelTestRequest(target, finalMessage, resolvedSubject);
    }

    static String buildWebHarnessReplyUrl(
            Path kompileHome,
            String peerHost,
            String sessionId,
            Path workingDir,
            String title) {
        String explicitBaseUrl = firstNonBlank(
                System.getenv("KOMPILE_KOURIER_WEB_URL"),
                System.getenv("KOMPILE_PUBLIC_WEB_URL"));
        String origin;
        if (explicitBaseUrl != null && (explicitBaseUrl.startsWith("http://") || explicitBaseUrl.startsWith("https://"))) {
            origin = explicitBaseUrl.replaceAll("/+$", "");
        } else {
            String host = resolveRoutableWebHost(kompileHome, peerHost);
            int port = 8081;
            boolean https = kompileHome != null
                    && Files.isRegularFile(kompileHome.resolve("certs").resolve("kompile-web.p12"));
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
            String scheme = https ? "https" : "http";
            String formattedHost = (host.contains(":") && !host.startsWith("[")) ? "[" + host + "]" : host;
            origin = scheme + "://" + formattedHost + ':' + port;
        }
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
     * Resolves an unambiguous, network-routable host for Web Harness links — avoiding bare
     * single-label Linux hostnames (like {@code fedora}) that fail DNS resolution from phones
     * or other machines.
     *
     * <p>Preference order:
     * <ol>
     *   <li>Explicit FQDN or IP passed via {@code explicitHost} (ignoring bare single-label names)</li>
     *   <li>Tailscale MagicDNS FQDN ({@code *.ts.net}) or ACME FQDN from local TLS metadata/SANs</li>
     *   <li>Routable Tailscale ({@code 100.64.0.0/10}) or LAN IPv4 from cert SANs or network interfaces</li>
     *   <li>{@code localhost} fallback</li>
     * </ol>
     */
    static String resolveRoutableWebHost(Path kompileHome, String explicitHost) {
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
                    // Inspect leaf cert SANs for a Tailscale/ACME FQDN or routable IPv4.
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
        // Prefer Tailscale CGNAT (100.64-127.x.x) first, then home/office LAN (192.168/10),
        // and deprioritize typical Docker/container bridges (172.16-31.x.x).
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

    private static String readTranscriptTitle(Path kompileHome, String sessionId) {
        if (kompileHome == null || sessionId == null || sessionId.contains("/") || sessionId.contains("\\") || sessionId.contains("..")) {
            return null;
        }
        Path transcript = kompileHome.resolve("conversations").resolve(sessionId + ".txt");
        if (!Files.isRegularFile(transcript)) {
            return null;
        }
        try {
            return blankToNull(KompileTranscriptFormat.readHeader(transcript).title());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String extractHeading(String text) {
        if (text == null || text.isBlank()) return null;
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
                return blankToNull(line.replaceFirst("^#+\\s*", ""));
            }
            if (line.startsWith("**") && line.endsWith("**") && line.length() > 4) {
                return blankToNull(line.substring(2, line.length() - 2));
            }
            break;
        }
        return null;
    }

    private static boolean alreadyHasReplyLink(String message, String sessionId) {
        if (message == null || sessionId == null) return false;
        return message.contains("#/chat") && message.contains("sessionId=" + sessionId);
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

    private ToolResult json(String title, Object value) throws Exception {
        return ToolResult.success(title, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }

    private static String required(JsonNode params, String name) throws ToolExecutionException {
        String value = params.path(name).asText("").trim();
        if (value.isEmpty()) {
            throw new ToolExecutionException("channel action requires '" + name + "'");
        }
        return value;
    }

    private static void requireConfirmation(JsonNode params, String operation)
            throws ToolExecutionException {
        if (!params.path("confirmed").asBoolean(false)) {
            throw new ToolExecutionException(operation + " requires confirmed=true");
        }
    }

    private static String safeMessage(Exception error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return message.length() <= 300 ? message : message.substring(0, 300);
    }
}
