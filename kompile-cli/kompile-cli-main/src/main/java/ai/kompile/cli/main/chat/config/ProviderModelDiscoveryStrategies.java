/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.models.LocalWebModelService;
import ai.kompile.cli.main.sync.PeerModelClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Provider-specific model-list routes.
 *
 * <p>Each descriptor binds one of these strategies explicitly. The endpoint
 * knowledge therefore stays reviewable per provider instead of growing a
 * central "try every common URL" switch.</p>
 */
final class ProviderModelDiscoveryStrategies {
    private ProviderModelDiscoveryStrategies() {
    }

    static ModelDiscovery.Strategy openAi() {
        return ProviderModelCatalogs.strategy("openai");
    }

    static ModelDiscovery.Strategy openAiCodex() {
        return CodexAppServerModelDiscovery::discover;
    }

    static ModelDiscovery.Strategy kompileLocal() {
        return context -> {
            if (!InstalledCliExtensions.isLocalRuntimePresent()) {
                return ModelDiscovery.Result.failure(
                        ModelDiscovery.Status.UNAVAILABLE,
                        "Local model serving is unavailable (local runtime not installed). "
                                + "Run `kompile install local-runtime` (or pull `runtime` from a peer) "
                                + "to enable local models, or use `kompile-peer` / a remote provider.",
                        List.of("local:kompile-local"));
            }
            List<LiveModelDiscovery.Model> models = KompileLocalModels.discover();
            if (models.isEmpty()) {
                return ModelDiscovery.Result.failure(
                        ModelDiscovery.Status.SUCCESS_EMPTY,
                        "No installed Kompile chat models found yet — choose Download from "
                                + "HuggingFace or a local path below",
                        List.of("local:kompile-local"));
            }
            return ModelDiscovery.Result.success(models, List.of("local:kompile-local"));
        };
    }

    static ModelDiscovery.Strategy browserWebGpu() {
        return context -> {
            Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            Map<String, Path> sdzMap = LocalWebModelService.discoverLocalSdzModels(home);
            List<LiveModelDiscovery.Model> webReady = new ArrayList<>();
            List<LiveModelDiscovery.Model> otherSdz = new ArrayList<>();
            for (Map.Entry<String, Path> entry : sdzMap.entrySet()) {
                SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(entry.getValue());
                if (!info.validZip()) {
                    continue;
                }
                LiveModelDiscovery.Model model = new LiveModelDiscovery.Model(
                        entry.getKey(),
                        List.of(),
                        Map.of(),
                        "",
                        false,
                        info.hasWebPlan() ? "browser-webgpu:" + info.shaderFormat() : "browser-webgpu:sdz",
                        0,
                        0);
                if (info.hasWebPlan()) {
                    webReady.add(model);
                } else {
                    otherSdz.add(model);
                }
            }
            List<LiveModelDiscovery.Model> models = new ArrayList<>(webReady.size() + otherSdz.size());
            models.addAll(webReady);
            models.addAll(otherSdz);
            if (models.isEmpty()) {
                models.addAll(KompileLocalModels.discover());
            }
            if (models.isEmpty()) {
                return ModelDiscovery.Result.failure(
                        ModelDiscovery.Status.SUCCESS_EMPTY,
                        "No local .sdz models found yet — download or import a model in Local Models first.",
                        List.of("local:browser-webgpu"));
            }
            return ModelDiscovery.Result.success(models, List.of("local:browser-webgpu"));
        };
    }

    static ModelDiscovery.Strategy kompilePeer() {
        return context -> {
            ObjectNode discovered = PeerModelClient.discoverAllPeerModels(
                    KompileHome.homeDirectory().toPath().toAbsolutePath().normalize());
            List<LiveModelDiscovery.Model> models = new ArrayList<>();
            for (JsonNode m : discovered.path("models")) {
                String qid = m.path("qualifiedId").asText("").trim();
                if (!qid.isEmpty()) {
                    List<String> variants = new ArrayList<>();
                    if (m.path("thinkingVariants").isArray()) {
                        for (JsonNode v : m.path("thinkingVariants")) {
                            String val = v.asText("").trim();
                            if (!val.isEmpty()) variants.add(val);
                        }
                    }
                    java.util.Map<String, String> labels = new java.util.LinkedHashMap<>();
                    if (m.path("thinkingLabels").isObject()) {
                        m.path("thinkingLabels").fields().forEachRemaining(e -> {
                            if (e.getValue().isTextual()) labels.put(e.getKey(), e.getValue().asText());
                        });
                    }
                    String defaultThinking = m.path("defaultThinking").asText("").trim();
                    int contextWindow = Math.max(0, m.path("contextWindow").asInt(0));
                    models.add(new LiveModelDiscovery.Model(
                            qid,
                            variants,
                            labels,
                            defaultThinking,
                            false,
                            variants.isEmpty() ? "" : "peer:chat_template",
                            contextWindow,
                            0));
                }
            }
            if (models.isEmpty()) {
                return ModelDiscovery.Result.failure(
                        ModelDiscovery.Status.SUCCESS_EMPTY,
                        "No paired peers are currently exposing local models, remote providers, or subagents. "
                                + "Start a peer listener with `kompile peer listen --allow-models --allow-providers --yes`.",
                        List.of("peer:kompile-peer"));
            }
            return ModelDiscovery.Result.success(models, List.of("peer:kompile-peer"));
        };
    }

    static ModelDiscovery.Strategy peerScoped(PeerModelClient.PeerVendorRef ref) {
        return context -> {
            Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            ObjectNode discovered;
            try {
                discovered = PeerModelClient.listPeerModels(home, ref.peerName());
            } catch (Exception e) {
                return ModelDiscovery.Result.failure(
                        ModelDiscovery.Status.UNAVAILABLE,
                        "Unable to reach peer '" + ref.peerName() + "': " + e.getMessage(),
                        List.of(ref.vendorId()));
            }
            List<LiveModelDiscovery.Model> models = new ArrayList<>();
            for (JsonNode m : discovered.path("models")) {
                String kind = m.path("kind").asText("local");
                if (ref.subagent()) {
                    if (!"subagent".equalsIgnoreCase(kind)) continue;
                    String agent = m.path("agent").asText(m.path("modelId").asText("")).trim();
                    if (!agent.isEmpty()) {
                        models.add(new LiveModelDiscovery.Model(
                                agent, List.of(), Map.of(), "", false, "peer:subagent", 0, 0));
                    }
                    continue;
                }
                if (!"provider".equalsIgnoreCase(kind)) continue;
                String remoteProv = m.path("remoteProvider").asText("").trim();
                String remoteAuth = m.path("authMethod").asText("").trim();
                if (!ref.remoteProvider().equalsIgnoreCase(remoteProv)) continue;
                if (ref.remoteAuthMethod() != null && !ref.remoteAuthMethod().isBlank()
                        && !remoteAuth.isEmpty() && !ref.remoteAuthMethod().equalsIgnoreCase(remoteAuth)) {
                    continue;
                }
                String modelId = m.path("modelId").asText("").trim();
                if (modelId.isEmpty()) {
                    String rawId = m.path("id").asText("").trim();
                    int slash = rawId.indexOf('/');
                    modelId = slash >= 0 ? rawId.substring(slash + 1) : rawId;
                }
                if (modelId.isEmpty()) continue;
                List<String> variants = new ArrayList<>();
                if (m.path("thinkingVariants").isArray()) {
                    for (JsonNode v : m.path("thinkingVariants")) {
                        String val = v.asText("").trim();
                        if (!val.isEmpty()) variants.add(val);
                    }
                }
                java.util.Map<String, String> labels = new java.util.LinkedHashMap<>();
                if (m.path("thinkingLabels").isObject()) {
                    m.path("thinkingLabels").fields().forEachRemaining(e -> {
                        if (e.getValue().isTextual()) labels.put(e.getKey(), e.getValue().asText());
                    });
                }
                String defaultThinking = m.path("defaultThinking").asText("").trim();
                int contextWindow = Math.max(0, m.path("contextWindow").asInt(0));
                models.add(new LiveModelDiscovery.Model(
                        modelId,
                        variants,
                        labels,
                        defaultThinking,
                        false,
                        "peer:" + ref.peerName() + "/" + remoteProv,
                        contextWindow,
                        0));
            }
            if (models.isEmpty()) {
                return ModelDiscovery.Result.failure(
                        ModelDiscovery.Status.SUCCESS_EMPTY,
                        "Peer '" + ref.peerName() + "' has no exposed models for " + ref.vendorId()
                                + ". Ensure the peer listener is running with --allow-providers.",
                        List.of(ref.vendorId()));
            }
            return ModelDiscovery.Result.success(models, List.of(ref.vendorId()));
        };
    }

    static ModelDiscovery.Strategy anthropic() {
        return ProviderModelCatalogs.strategy("anthropic");
    }

    static ModelDiscovery.Strategy gemini() {
        return ProviderModelCatalogs.strategy("gemini");
    }

    static ModelDiscovery.Strategy openRouter() {
        return ProviderModelCatalogs.strategy("openrouter");
    }

    static ModelDiscovery.Strategy xai() {
        return ProviderModelCatalogs.strategy("xai");
    }

    static ModelDiscovery.Strategy zai() {
        return ProviderModelCatalogs.strategy("zai");
    }

    static ModelDiscovery.Strategy githubCopilot() {
        return ProviderModelCatalogs.strategy("github-copilot");
    }

    static ModelDiscovery.Strategy radius() {
        return ProviderModelCatalogs.strategy("radius");
    }

    static ModelDiscovery.Strategy deepSeek() {
        return ProviderModelCatalogs.strategy("deepseek");
    }

    static ModelDiscovery.Strategy groq() {
        return ProviderModelCatalogs.strategy("groq");
    }

    static ModelDiscovery.Strategy qwen() {
        return ProviderModelCatalogs.strategy("qwen");
    }

    static ModelDiscovery.Strategy fireworks() {
        return ProviderModelCatalogs.strategy("fireworks");
    }

    static ModelDiscovery.Strategy together() {
        return ProviderModelCatalogs.strategy("together");
    }
}
