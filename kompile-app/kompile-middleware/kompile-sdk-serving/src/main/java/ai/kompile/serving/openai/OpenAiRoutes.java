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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        router.get("/v1/serving/stats").handler(this::handleServingStats);
        router.get("/v1/models").handler(this::handleListModels);
        router.get("/v1/adapters").handler(this::handleListAdapters);
        router.post("/v1/adapters").handler(this::handleLoadAdapter);
        router.delete("/v1/adapters/:adapterId").handler(this::handleUnloadAdapter);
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

    private void handleServingStats(RoutingContext ctx) {
        try {
            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(modelBridge.getServingStats()));
        } catch (Exception e) {
            sendError(ctx, 500, "Failed to collect serving stats: " + e.getMessage());
        }
    }

    private void handleListModels(RoutingContext ctx) {
        try {
            long created = System.currentTimeMillis() / 1000;
            List<ModelListResponse.ModelObject> models = new ArrayList<>();
            models.add(ModelListResponse.ModelObject.builder()
                    .id(modelBridge.getModelId())
                    .object("model")
                    .created(created)
                    .ownedBy("local")
                    .build());
            for (String adapterId : modelBridge.listAdapterIds()) {
                models.add(ModelListResponse.ModelObject.builder()
                        .id(modelBridge.getModelId() + ":" + adapterId)
                        .object("model")
                        .created(created)
                        .ownedBy("local-lora")
                        .build());
            }
            ModelListResponse response = ModelListResponse.builder()
                    .object("list")
                    .data(models)
                    .build();

            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            sendError(ctx, 500, "Failed to list models: " + e.getMessage());
        }
    }

    private void handleListAdapters(RoutingContext ctx) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("object", "list");
            body.put("model", modelBridge.getModelId());
            body.put("data", modelBridge.describeAdapters());
            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(body));
        } catch (Exception e) {
            sendError(ctx, 500, "Failed to list adapters: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void handleLoadAdapter(RoutingContext ctx) {
        try {
            String raw = ctx.body().asString();
            Map<String, Object> req = objectMapper.readValue(raw, Map.class);
            String adapterId = req != null && req.get("adapter_id") != null
                    ? String.valueOf(req.get("adapter_id")).trim()
                    : (req != null && req.get("adapterId") != null ? String.valueOf(req.get("adapterId")).trim() : "");
            String pathStr = req != null && req.get("path") != null ? String.valueOf(req.get("path")).trim() : "";
            if (adapterId.isEmpty() || pathStr.isEmpty()) {
                sendError(ctx, 400, "adapter_id and path are required");
                return;
            }
            ctx.vertx().executeBlocking(promise -> {
                try {
                    promise.complete(modelBridge.loadAdapter(adapterId, Path.of(pathStr)));
                } catch (Exception e) {
                    promise.fail(e);
                }
            }, false, ar -> {
                if (ar.succeeded()) {
                    try {
                        ctx.response()
                                .putHeader("Content-Type", "application/json")
                                .end(objectMapper.writeValueAsString(ar.result()));
                    } catch (Exception e) {
                        sendError(ctx, 500, "Failed to serialize adapter response: " + e.getMessage());
                    }
                } else {
                    Throwable cause = ar.cause();
                    if (cause instanceof IllegalArgumentException || cause instanceof IOException) {
                        sendError(ctx, 400, cause.getMessage());
                    } else if (cause instanceof IllegalStateException) {
                        sendError(ctx, 409, cause.getMessage());
                    } else {
                        sendError(ctx, 500, "Failed to load adapter: " + cause.getMessage());
                    }
                }
            });
        } catch (Exception e) {
            sendError(ctx, 400, "Invalid adapter load request: " + e.getMessage());
        }
    }

    private void handleUnloadAdapter(RoutingContext ctx) {
        String adapterId = ctx.pathParam("adapterId");
        if (adapterId == null || adapterId.isBlank()) {
            sendError(ctx, 400, "adapterId path parameter is required");
            return;
        }
        boolean removed = modelBridge.unregisterAdapter(adapterId.trim());
        if (!removed) {
            sendError(ctx, 404, "Adapter not found: " + adapterId);
            return;
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", adapterId.trim());
            body.put("object", "adapter");
            body.put("deleted", true);
            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(objectMapper.writeValueAsString(body));
        } catch (Exception e) {
            sendError(ctx, 500, "Failed to serialize adapter delete response: " + e.getMessage());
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
            if (Boolean.TRUE.equals(request.getStream())) {
                handleStreamingLegacyCompletion(ctx, request);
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

    private void handleStreamingLegacyCompletion(RoutingContext ctx, CompletionRequest request) {
        HttpServerResponse response = ctx.response();
        response.putHeader("Content-Type", "text/event-stream");
        response.putHeader("Cache-Control", "no-cache");
        response.putHeader("Connection", "keep-alive");
        response.setChunked(true);

        AtomicBoolean clientCancelled = new AtomicBoolean(false);
        response.closeHandler(v -> clientCancelled.set(true));
        response.exceptionHandler(err -> clientCancelled.set(true));

        ctx.vertx().executeBlocking(promise -> {
            try {
                modelBridge.generateCompletionStreaming(request, defaultConfig,
                        chunk -> {
                            if (clientCancelled.get() || response.closed() || response.ended()) {
                                clientCancelled.set(true);
                                return;
                            }
                            try {
                                response.write("data: " + objectMapper.writeValueAsString(chunk) + "\n\n");
                            } catch (Exception e) {
                                clientCancelled.set(true);
                                log.error("Failed to serialize completion chunk", e);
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
                log.error("Streaming legacy completion failed", ar.cause());
                if (!response.ended() && !response.closed()) {
                    response.end();
                }
            }
        });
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
