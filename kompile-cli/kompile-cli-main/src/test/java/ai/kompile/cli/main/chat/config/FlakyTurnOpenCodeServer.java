package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stand-in for {@code opencode serve} whose turn(s) end with an in-band provider
 * error before a later turn succeeds — the flaky-connection shape the unified
 * retry loop recovers from instead of terminating the turn.
 */
final class FlakyTurnOpenCodeServer implements AutoCloseable {

    final AtomicInteger messagePosts = new AtomicInteger();
    private final List<String> messageBodies = new ArrayList<>();
    private final HttpServer server;
    private final String sessionId;
    private final int failuresBeforeSuccess;
    private final String failureMessage;

    FlakyTurnOpenCodeServer(String sessionId, int failuresBeforeSuccess, String failureMessage)
            throws IOException {
        this.sessionId = sessionId;
        this.failuresBeforeSuccess = failuresBeforeSuccess;
        this.failureMessage = failureMessage;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/event", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.createContext("/session/" + sessionId + "/message", exchange -> {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, "[]");
                return;
            }
            byte[] body = exchange.getRequestBody().readAllBytes();
            synchronized (messageBodies) {
                messageBodies.add(new String(body, StandardCharsets.UTF_8));
            }
            int post = messagePosts.incrementAndGet();
            String response = post <= failuresBeforeSuccess
                    ? "{\"info\":{\"id\":\"msg_bad\",\"role\":\"assistant\","
                    + "\"error\":{\"name\":\"APIError\",\"data\":{\"message\":\""
                    + failureMessage + "\"}}},\"parts\":[{\"type\":\"step-start\"}]}"
                    : "{\"info\":{\"id\":\"msg_ok\",\"role\":\"assistant\","
                    + "\"finish\":\"stop\"},"
                    + "\"parts\":[{\"type\":\"text\",\"text\":\"Recovered answer.\"}]}";
            respond(exchange, response);
        });
        server.start();
    }

    OpenCodeServeClient client(ObjectMapper objectMapper) {
        return new OpenCodeServeClient(objectMapper, Path.of("."), HttpClient.newHttpClient(),
                "http://127.0.0.1:" + server.getAddress().getPort(), sessionId);
    }

    List<String> bodies() {
        synchronized (messageBodies) {
            return List.copyOf(messageBodies);
        }
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
