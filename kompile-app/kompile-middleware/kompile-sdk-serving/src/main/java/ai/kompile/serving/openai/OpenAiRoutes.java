package ai.kompile.serving.openai;

import ai.kompile.serving.openai.dto.*;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registers OpenAI-compatible HTTP routes on a Vert.x Router.
 */
public class OpenAiRoutes {

    private static final Logger log = LoggerFactory.getLogger(OpenAiRoutes.class);

    private final ModelBridge modelBridge;
    private final SamplingConfig defaultConfig;
    private final ObjectMapper objectMapper;

    public OpenAiRoutes(ModelBridge modelBridge, SamplingConfig defaultConfig) {
        this.modelBridge = modelBridge;
        this.defaultConfig = defaultConfig;
        this.objectMapper = JsonUtils.standardMapper();
    }

    /**
     * Registers all routes on the given router.
     */
    public void register(Router router) {
        router.route().handler(BodyHandler.create());

        router.get("/health").handler(this::handleHealth);
        router.get("/metrics").handler(this::handleMetrics);
        router.get("/v1/models").handler(this::handleListModels);
        router.post("/v1/chat/completions").handler(this::handleChatCompletions);
        router.post("/v1/completions").handler(this::handleCompletions);
        router.post("/v1/embeddings").handler(this::handleEmbeddings);
    }

    private void handleMetrics(RoutingContext ctx) {
        ctx.response()
                .putHeader("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
                .end(modelBridge.getPrometheusMetrics());
    }

    private void handleHealth(RoutingContext ctx) {
        try {
            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(modelBridge.getHealthStatus()));
        } catch (Exception e) {
            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end("{\"status\":\"ok\"}");
        }
    }

    private void handleListModels(RoutingContext ctx) {
        try {
            ModelListResponse response = ModelListResponse.builder()
                    .object("list")
                    .data(Collections.singletonList(
                            ModelListResponse.ModelObject.builder()
                                    .id(modelBridge.getModelId())
                                    .object("model")
                                    .created(System.currentTimeMillis() / 1000)
                                    .ownedBy("local")
                                    .build()))
                    .build();

            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            sendError(ctx, 500, "Failed to list models: " + e.getMessage());
        }
    }

    private void handleChatCompletions(RoutingContext ctx) {
        try {
            String body = ctx.body().asString();
            ChatCompletionRequest request = objectMapper.readValue(body, ChatCompletionRequest.class);

            if (request.getMessages() == null || request.getMessages().isEmpty()) {
                sendError(ctx, 400, "messages field is required and must not be empty");
                return;
            }

            boolean stream = request.getStream() != null && request.getStream();

            if (stream) {
                handleStreamingCompletion(ctx, request);
            } else {
                handleNonStreamingCompletion(ctx, request);
            }
        } catch (Exception e) {
            log.error("Error handling chat completion request", e);
            sendError(ctx, 500, "Internal server error: " + e.getMessage());
        }
    }

    private void handleNonStreamingCompletion(RoutingContext ctx, ChatCompletionRequest request) {
        // Run generation on a worker thread to avoid blocking the event loop
        ctx.vertx().executeBlocking(promise -> {
            try {
                ChatCompletionResponse response = modelBridge.generate(request, defaultConfig);
                promise.complete(response);
            } catch (Exception e) {
                promise.fail(e);
            }
        }, false, ar -> {
            if (ar.succeeded()) {
                try {
                    ChatCompletionResponse response = (ChatCompletionResponse) ar.result();
                    ctx.response()
                            .putHeader("Content-Type", "application/json")
                            .end(objectMapper.writeValueAsString(response));
                } catch (Exception e) {
                    sendError(ctx, 500, "Failed to serialize response: " + e.getMessage());
                }
            } else {
                Throwable cause = ar.cause();
                if (cause instanceof ContinuousBatchScheduler.QueueFullException qfe) {
                    ctx.response().putHeader("Retry-After", String.valueOf(qfe.getRetryAfterSeconds()));
                    sendError(ctx, 429, "Serving queue full (" + qfe.getQueueDepth() + "/" + qfe.getMaxQueueDepth() + "); retry later");
                } else {
                    log.error("Generation failed", cause);
                    sendError(ctx, 500, "Generation failed: " + cause.getMessage());
                }
            }
        });
    }

    private void handleStreamingCompletion(RoutingContext ctx, ChatCompletionRequest request) {
        HttpServerResponse response = ctx.response();
        response.putHeader("Content-Type", "text/event-stream");
        response.putHeader("Cache-Control", "no-cache");
        response.putHeader("Connection", "keep-alive");
        response.setChunked(true);

        AtomicBoolean clientCancelled = new AtomicBoolean(false);
        response.closeHandler(v -> clientCancelled.set(true));
        response.exceptionHandler(err -> clientCancelled.set(true));

        // Run generation on a worker thread
        ctx.vertx().executeBlocking(promise -> {
            try {
                modelBridge.generateStreaming(request, defaultConfig,
                        chunk -> {
                            if (clientCancelled.get() || response.closed() || response.ended()) {
                                clientCancelled.set(true);
                                return;
                            }
                            try {
                                String json = objectMapper.writeValueAsString(chunk);
                                response.write("data: " + json + "\n\n");
                            } catch (Exception e) {
                                clientCancelled.set(true);
                                log.error("Failed to serialize chunk", e);
                            }
                        },
                        () -> {
                            if (!clientCancelled.get() && !response.closed() && !response.ended()) {
                                response.write("data: [DONE]\n\n");
                                response.end();
                            }
                        },
                        clientCancelled);
                promise.complete();
            } catch (Exception e) {
                promise.fail(e);
            }
        }, false, ar -> {
            if (ar.failed()) {
                log.error("Streaming generation failed", ar.cause());
                if (!response.ended() && !response.closed()) {
                    response.end();
                }
            }
        });
    }

    private void handleCompletions(RoutingContext ctx) {
        try {
            String body = ctx.body().asString();
            CompletionRequest request = objectMapper.readValue(body, CompletionRequest.class);
            if (request.getPrompt() == null) {
                sendError(ctx, 400, "prompt field is required");
                return;
            }
            ctx.vertx().executeBlocking(promise -> {
                try {
                    promise.complete(modelBridge.generateCompletion(request, defaultConfig));
                } catch (Exception e) {
                    promise.fail(e);
                }
            }, false, ar -> {
                if (ar.succeeded()) {
                    try {
                        CompletionResponse response = (CompletionResponse) ar.result();
                        ctx.response()
                                .putHeader("Content-Type", "application/json")
                                .end(objectMapper.writeValueAsString(response));
                    } catch (Exception e) {
                        sendError(ctx, 500, "Failed to serialize completion response: " + e.getMessage());
                    }
                } else {
                    Throwable cause = ar.cause();
                    if (cause instanceof ContinuousBatchScheduler.QueueFullException qfe) {
                        ctx.response().putHeader("Retry-After", String.valueOf(qfe.getRetryAfterSeconds()));
                        sendError(ctx, 429, "Serving queue full (" + qfe.getQueueDepth() + "/" + qfe.getMaxQueueDepth() + "); retry later");
                    } else if (cause instanceof IllegalArgumentException) {
                        sendError(ctx, 400, cause.getMessage());
                    } else {
                        log.error("Completion generation failed", cause);
                        sendError(ctx, 500, "Completion failed: " + cause.getMessage());
                    }
                }
            });
        } catch (Exception e) {
            log.error("Error handling completion request", e);
            sendError(ctx, 400, "Invalid completion request: " + e.getMessage());
        }
    }

    private void handleEmbeddings(RoutingContext ctx) {
        try {
            String body = ctx.body().asString();
            EmbeddingRequest request = objectMapper.readValue(body, EmbeddingRequest.class);
            if (request.getInput() == null) {
                sendError(ctx, 400, "input field is required");
                return;
            }
            ctx.vertx().executeBlocking(promise -> {
                try {
                    promise.complete(modelBridge.createEmbeddings(request));
                } catch (Exception e) {
                    promise.fail(e);
                }
            }, false, ar -> {
                if (ar.succeeded()) {
                    try {
                        EmbeddingResponse response = (EmbeddingResponse) ar.result();
                        ctx.response()
                                .putHeader("Content-Type", "application/json")
                                .end(objectMapper.writeValueAsString(response));
                    } catch (Exception e) {
                        sendError(ctx, 500, "Failed to serialize embeddings response: " + e.getMessage());
                    }
                } else {
                    Throwable cause = ar.cause();
                    if (cause instanceof IllegalArgumentException) {
                        sendError(ctx, 400, cause.getMessage());
                    } else if (cause instanceof UnsupportedOperationException) {
                        sendError(ctx, 501, cause.getMessage());
                    } else {
                        log.error("Embeddings generation failed", cause);
                        sendError(ctx, 500, "Embeddings failed: " + cause.getMessage());
                    }
                }
            });
        } catch (Exception e) {
            log.error("Error handling embeddings request", e);
            sendError(ctx, 400, "Invalid embeddings request: " + e.getMessage());
        }
    }

    private void sendError(RoutingContext ctx, int statusCode, String message) {
        try {
            ErrorResponse error = ErrorResponse.of(message, "invalid_request_error",
                    statusCode == 400 ? "invalid_request" : "server_error");
            ctx.response()
                    .setStatusCode(statusCode)
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(error));
        } catch (Exception e) {
            ctx.response()
                    .setStatusCode(500)
                    .end("{\"error\":{\"message\":\"Internal error\"}}");
        }
    }
}
