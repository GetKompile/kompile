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
import ai.kompile.cli.main.auth.channel.ChannelControlPlaneClient;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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
        String peerHost = firstNonBlank(
                System.getenv("KOMPILE_KOURIER_PEER_HOST"),
                KompileHomeIdentity.localHostname());
        String scheduleTitle = blankToNull(System.getenv("KOMPILE_KOURIER_SCHEDULE_TITLE"));
        String scheduleId = blankToNull(System.getenv("KOMPILE_KOURIER_SCHEDULE_ID"));

        String transcriptTitle = readTranscriptTitle(kompileHome, sessionId);
        String chatTitle = firstNonBlank(scheduleTitle, transcriptTitle);
        boolean isKourierSession = (sessionId != null && sessionId.startsWith("kourier-"))
                || scheduleId != null
                || scheduleTitle != null;

        // 1. Resolve a meaningful subject/title instead of generic "Kompile message"
        String baseSubject = firstNonBlank(explicitSubject, chatTitle, extractHeading(rawMessage));
        String resolvedSubject = baseSubject;
        if (resolvedSubject != null && isKourierSession) {
            String lower = resolvedSubject.toLowerCase(java.util.Locale.ROOT);
            if (!lower.contains("kourier") && peerHost != null && !peerHost.isBlank()) {
                resolvedSubject = "[Kourier · " + peerHost + "] " + resolvedSubject;
            }
        }
        if (resolvedSubject != null && resolvedSubject.length() > 160) {
            resolvedSubject = resolvedSubject.substring(0, 157) + "...";
        }

        // 2. Append peer origin + clickable Web Harness reply link when tied to a chat session
        String finalMessage = rawMessage;
        if (sessionId != null && !alreadyHasReplyLink(rawMessage, sessionId)) {
            String replyUrl = buildWebHarnessReplyUrl(kompileHome, peerHost, sessionId, workingDir, chatTitle);
            StringBuilder footer = new StringBuilder();
            footer.append("\n\n---\n");
            if (peerHost != null && !peerHost.isBlank()) {
                footer.append("Peer: ").append(peerHost).append("\n");
            }
            footer.append("Chat: ");
            if (chatTitle != null) {
                footer.append(chatTitle).append(" (").append(sessionId).append(")");
            } else {
                footer.append(sessionId);
            }
            footer.append("\nReply in Web Harness: ").append(replyUrl);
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
        String host = (peerHost != null && !peerHost.isBlank()) ? peerHost.trim() : "localhost";
        int port = 8081;
        boolean https = Files.isRegularFile(kompileHome.resolve("certs").resolve("kompile-web.p12"));
        try {
            List<InstanceInfo> live = InstanceRegistry.listLive(kompileHome);
            for (InstanceInfo info : live) {
                if (info == null) continue;
                String type = info.getType() == null ? "" : info.getType().toLowerCase(java.util.Locale.ROOT);
                if (("chat".equals(type) || type.contains("chat-harness")) && info.getPort() > 0) {
                    port = info.getPort();
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        String scheme = https ? "https" : "http";
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(host).append(':').append(port)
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
