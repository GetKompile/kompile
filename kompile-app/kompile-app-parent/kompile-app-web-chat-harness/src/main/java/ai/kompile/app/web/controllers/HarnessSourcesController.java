/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessSourcesWebService;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Web harness REST surface for listing, browsing, searching, connecting, writing, pulling,
 * and pushing unified harness sources (TLS peers, blob stores, local dirs, external harnesses)
 * across all portable component families (memories, transcripts, skills, roles, prompts, config).
 */
@RestController
@RequestMapping("/api/agents/chat/sources")
public class HarnessSourcesController {

    private static final Logger log = LoggerFactory.getLogger(HarnessSourcesController.class);

    /** Query parameter naming the project directory a request is scoped to. */
    public static final String PROJECT_PARAM = "projectDirectory";

    public record ApplyRequest(boolean apply) { }

    public record AddSourceRequest(
            String name,
            String type,
            String ref,
            String mode,
            List<String> components,
            Integer priority,
            String prefix,
            Boolean autoIncludeInSearch,
            List<String> defaultWriteFor,
            String description,
            String credential) {
        public AddSourceRequest(
                String name, String type, String ref, String mode, List<String> components,
                Integer priority, String prefix, Boolean autoIncludeInSearch, String description) {
            this(name, type, ref, mode, components, priority, prefix, autoIncludeInSearch, null, description, null);
        }

        public AddSourceRequest(
                String name, String type, String ref, String mode, List<String> components,
                Integer priority, String prefix, Boolean autoIncludeInSearch, List<String> defaultWriteFor,
                String description) {
            this(name, type, ref, mode, components, priority, prefix, autoIncludeInSearch, defaultWriteFor,
                    description, null);
        }
    }

    public record ConfigureSourceRequest(
            Boolean enabled,
            String mode,
            List<String> components,
            Integer priority,
            String prefix,
            Boolean autoIncludeInSearch,
            List<String> defaultWriteFor) {
        public ConfigureSourceRequest(
                Boolean enabled, String mode, List<String> components,
                Integer priority, String prefix, Boolean autoIncludeInSearch) {
            this(enabled, mode, components, priority, prefix, autoIncludeInSearch, null);
        }
    }

    public record TestRequest(String name) { }

    public record WriteItemRequest(String component, String path, String content) { }

    public record DeleteItemRequest(String component, String path) { }

    public record TransferRequest(List<String> components, List<String> paths, boolean apply) { }

    public record InstallFromSourceRequest(
            String artifactId,
            String kind,
            String backend,
            boolean replace,
            boolean apply) { }

    public record AddPeerRequest(
            String name,
            String address,
            String fingerprint,
            String tokenFile,
            boolean autoAttachSource) { }

    public record PeerArtifactTransferRequest(
            String direction,
            List<String> artifacts,
            String backend,
            boolean apply) { }

    public record StartPeerListenerRequest(
            String bind,
            Integer port,
            List<String> components,
            List<String> searchComponents,
            Boolean allowSearch,
            boolean allowArtifacts,
            boolean allowDelete,
            boolean allowJudge,
            Boolean autoInit,
            Boolean broadcast,
            Boolean allowModels,
            Boolean allowProviders,
            List<String> exposedProviders) {
        public StartPeerListenerRequest(
                String bind, Integer port, List<String> components, List<String> searchComponents,
                Boolean allowSearch, boolean allowArtifacts, boolean allowDelete, boolean allowJudge,
                Boolean autoInit, Boolean broadcast) {
            this(bind, port, components, searchComponents, allowSearch, allowArtifacts,
                    allowDelete, allowJudge, autoInit, broadcast, Boolean.FALSE, Boolean.FALSE, List.of());
        }

        public StartPeerListenerRequest(
                String bind, Integer port, List<String> components, List<String> searchComponents,
                Boolean allowSearch, boolean allowArtifacts, boolean allowDelete, boolean allowJudge,
                Boolean autoInit, Boolean broadcast, Boolean allowModels) {
            this(bind, port, components, searchComponents, allowSearch, allowArtifacts,
                    allowDelete, allowJudge, autoInit, broadcast, allowModels, Boolean.FALSE, List.of());
        }
    }

    public record LocalModelDownloadRequest(String repository, String revision, String quant) {
        public LocalModelDownloadRequest(String repository, String revision) {
            this(repository, revision, null);
        }
    }

    public record LocalModelStartRequest(
            String modelId,
            Integer port,
            boolean viaStaging,
            Integer maxPrefillLength,
            Integer maxKvCacheLength,
            Integer prefillChunkSize,
            boolean restart) {
        public LocalModelStartRequest(String modelId, Integer port, boolean viaStaging) {
            this(modelId, port, viaStaging, null, null, null, false);
        }

        public LocalModelStartRequest(
                String modelId,
                Integer port,
                boolean viaStaging,
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize) {
            this(modelId, port, viaStaging, maxPrefillLength, maxKvCacheLength, prefillChunkSize, false);
        }
    }

    public record LocalModelRuntimeConfigRequest(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention,
            String maxQueueDepth,
            String enableNgramSpeculation,
            String enableKvPreemption,
            String enableKvHostSwap,
            String enablePersistentPrefixCache,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            String enableAsyncDetokenization,
            String enableRuntimeLoraHooks,
            String idleUnloadMinutes,
            String maxResidentServers,
            String maxNewTokens,
            String speculativeDrafter,
            String maxSpeculativeTokens,
            String draftModelPath,
            String decodeStrategy,
            String mtpHeadPath) {
        public LocalModelRuntimeConfigRequest(
                String modelId,
                String maxPrefillLength,
                String maxKvCacheLength,
                String prefillChunkSize,
                boolean reset,
                String maxStreams,
                String pagedKvBlockSize,
                String failClosedMemoryAdmission,
                String decodePipelineDepth,
                String pagedKvAttention,
                String maxQueueDepth,
                String enableNgramSpeculation,
                String enableKvPreemption,
                String enableKvHostSwap,
                String enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                String enableAsyncDetokenization,
                String enableRuntimeLoraHooks,
                String idleUnloadMinutes,
                String maxResidentServers,
                String maxNewTokens,
                String speculativeDrafter,
                String maxSpeculativeTokens,
                String draftModelPath,
                String decodeStrategy) {
            this(modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                    pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                    enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                    activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    idleUnloadMinutes, maxResidentServers, maxNewTokens,
                    speculativeDrafter, maxSpeculativeTokens, draftModelPath, decodeStrategy, null);
        }
        public LocalModelRuntimeConfigRequest(
                String modelId,
                String maxPrefillLength,
                String maxKvCacheLength,
                String prefillChunkSize,
                boolean reset) {
            this(modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                    null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null,
                    null, null, null, null);
        }

        public LocalModelRuntimeConfigRequest(
                String modelId,
                String maxPrefillLength,
                String maxKvCacheLength,
                String prefillChunkSize,
                boolean reset,
                String maxStreams,
                String pagedKvBlockSize,
                String failClosedMemoryAdmission,
                String decodePipelineDepth,
                String pagedKvAttention,
                String maxQueueDepth,
                String enableNgramSpeculation,
                String enableKvPreemption,
                String enableKvHostSwap,
                String enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                String enableAsyncDetokenization,
                String enableRuntimeLoraHooks) {
            this(modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                    pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                    enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                    activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    null, null, null,
                    null, null, null, null);
        }

        public LocalModelRuntimeConfigRequest(
                String modelId,
                String maxPrefillLength,
                String maxKvCacheLength,
                String prefillChunkSize,
                boolean reset,
                String maxStreams,
                String pagedKvBlockSize,
                String failClosedMemoryAdmission,
                String decodePipelineDepth,
                String pagedKvAttention,
                String maxQueueDepth,
                String enableNgramSpeculation,
                String enableKvPreemption,
                String enableKvHostSwap,
                String enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                String enableAsyncDetokenization,
                String enableRuntimeLoraHooks,
                String idleUnloadMinutes,
                String maxResidentServers) {
            this(modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                    pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                    enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                    activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    idleUnloadMinutes, maxResidentServers, null,
                    null, null, null, null);
        }

        public LocalModelRuntimeConfigRequest(
                String modelId,
                String maxPrefillLength,
                String maxKvCacheLength,
                String prefillChunkSize,
                boolean reset,
                String maxStreams,
                String pagedKvBlockSize,
                String failClosedMemoryAdmission,
                String decodePipelineDepth,
                String pagedKvAttention,
                String maxQueueDepth,
                String enableNgramSpeculation,
                String enableKvPreemption,
                String enableKvHostSwap,
                String enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                String enableAsyncDetokenization,
                String enableRuntimeLoraHooks,
                String idleUnloadMinutes,
                String maxResidentServers,
                String maxNewTokens) {
            this(modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                    pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                    enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                    activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    idleUnloadMinutes, maxResidentServers, maxNewTokens,
                    null, null, null, null);
        }
    }

    public record LocalModelDiagnosticsRequest(
            String dspDiagnostics,
            String dspDiagnosticsLevel,
            Boolean opTiming,
            Boolean tritonVerbose,
            Boolean debug,
            Boolean verbose,
            Boolean javacppLoggerDebug,
            boolean reset,
            String servingLogLevel) {
        public LocalModelDiagnosticsRequest(
                String dspDiagnostics,
                String dspDiagnosticsLevel,
                Boolean opTiming,
                Boolean tritonVerbose,
                Boolean debug,
                Boolean verbose,
                Boolean javacppLoggerDebug,
                boolean reset) {
            this(dspDiagnostics, dspDiagnosticsLevel, opTiming, tritonVerbose,
                    debug, verbose, javacppLoggerDebug, reset, null);
        }
    }

    public record LocalModelActionRequest(String modelId) { }

    public record AddBlobStoreRequest(
            String name,
            String provider,
            String localPath,
            String endpoint,
            String bucket,
            String region,
            String prefix,
            String fingerprint,
            String secretFile,
            boolean useEnvCredentials,
            boolean readOnly,
            boolean autoAttachSource) { }

    private final HarnessSourcesWebService service;

    public HarnessSourcesController(HarnessSourcesWebService service) {
        this.service = service;
    }

    @GetMapping
    public ObjectNode status() {
        return invoke(service::status);
    }

    @GetMapping("/discover")
    public ObjectNode discover() {
        return invoke(service::discover);
    }

    @GetMapping("/explain")
    public ObjectNode explain(@RequestParam(defaultValue = "all") String section,
                              @RequestParam(defaultValue = "false") boolean probePeers) {
        return invoke(() -> service.explain(section, probePeers));
    }

    @PostMapping("/auto-attach")
    public ObjectNode autoAttach(@RequestBody(required = false) ApplyRequest request) {
        boolean apply = request != null && request.apply();
        return invoke(() -> service.autoAttach(apply));
    }

    @PostMapping
    public ObjectNode addSource(@RequestBody AddSourceRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.addSource(
                req.name(), req.type(), req.ref(), req.mode(),
                req.components(), req.priority(), req.prefix(),
                req.autoIncludeInSearch(), req.defaultWriteFor(), req.description(), req.credential()));
    }

    @PutMapping("/{name}")
    public ObjectNode configureSource(@PathVariable String name, @RequestBody ConfigureSourceRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.configureSource(
                name, req.enabled(), req.mode(), req.components(),
                req.priority(), req.prefix(), req.autoIncludeInSearch(), req.defaultWriteFor()));
    }

    @DeleteMapping("/{name}")
    public ObjectNode removeSource(@PathVariable String name) {
        return invoke(() -> service.removeSource(name));
    }

    @PostMapping("/test")
    public ObjectNode testSources(@RequestBody(required = false) TestRequest req) {
        return invoke(() -> service.testSources(req != null ? req.name() : null));
    }

    @GetMapping("/search")
    public ObjectNode search(@RequestParam String query,
                             @RequestParam(required = false) String components,
                             @RequestParam(required = false) String source,
                             @RequestParam(defaultValue = "true") boolean includeLocal,
                             @RequestParam(defaultValue = "25") int limit) {
        List<String> compList = (components == null || components.isBlank())
                ? List.of()
                : Arrays.stream(components.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return invoke(() -> service.search(query, compList, source, includeLocal, limit));
    }

    @GetMapping("/{source}/items")
    public ObjectNode listItems(@PathVariable String source,
                                @RequestParam String component,
                                @RequestParam(required = false) String prefix,
                                @RequestParam(required = false) String query,
                                @RequestParam(defaultValue = "0") int offset,
                                @RequestParam(defaultValue = "100") int limit) {
        return invoke(() -> service.listItems(source, component, prefix, query, offset, limit));
    }

    @GetMapping("/{source}/read")
    public ObjectNode readItem(@PathVariable String source,
                               @RequestParam String component,
                               @RequestParam String path,
                               @RequestParam(defaultValue = "1") int offset,
                               @RequestParam(defaultValue = "200") int limit) {
        return invoke(() -> service.readItem(source, component, path, offset, limit));
    }

    @PostMapping("/{source}/write")
    public ObjectNode writeItem(@PathVariable String source, @RequestBody WriteItemRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.writeItem(source, req.component(), req.path(), req.content()));
    }

    @PostMapping("/{source}/delete")
    public ObjectNode deleteItem(@PathVariable String source, @RequestBody DeleteItemRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.deleteItem(source, req.component(), req.path()));
    }

    @PostMapping("/{source}/pull")
    public ObjectNode pull(@PathVariable String source, @RequestBody(required = false) TransferRequest req) {
        List<String> comps = req != null ? req.components() : List.of();
        List<String> paths = req != null ? req.paths() : List.of();
        boolean apply = req != null && req.apply();
        return invoke(() -> service.pull(source, comps, paths, apply));
    }

    @PostMapping("/{source}/push")
    public ObjectNode push(@PathVariable String source, @RequestBody(required = false) TransferRequest req) {
        List<String> comps = req != null ? req.components() : List.of();
        List<String> paths = req != null ? req.paths() : List.of();
        boolean apply = req != null && req.apply();
        return invoke(() -> service.push(source, comps, paths, apply));
    }

    @GetMapping("/{source}/catalog")
    public ObjectNode sourceCatalog(@PathVariable String source,
                                    @RequestParam(required = false) String kind) {
        return invoke(() -> service.sourceCatalog(source, kind));
    }

    @PostMapping("/{source}/install")
    public ObjectNode installFromSource(@PathVariable String source,
                                        @RequestBody(required = false) InstallFromSourceRequest req) {
        String artifactId = req != null ? req.artifactId() : null;
        String kind = req != null ? req.kind() : null;
        String backend = req != null ? req.backend() : null;
        boolean replace = req != null && req.replace();
        boolean apply = req != null && req.apply();
        return invoke(() -> service.installFromSource(source, artifactId, kind, backend, replace, apply));
    }

    @GetMapping("/peers")
    public ObjectNode listPeers() {
        return invoke(service::listPeers);
    }

    @GetMapping("/peers/discover")
    public ObjectNode discoverPeers(@RequestParam(required = false) Integer timeoutMs) {
        return invoke(() -> service.discoverPeers(timeoutMs));
    }

    @PostMapping("/peers/reconnect")
    public ObjectNode reconnectPeers(@RequestParam(required = false) String peer) {
        return invoke(() -> service.reconnectPeers(peer));
    }

    @PostMapping("/peers/init")
    public ObjectNode initPeerIdentity() {
        return invoke(service::initPeerIdentity);
    }

    @PostMapping("/peers")
    public ObjectNode addPeer(@RequestBody AddPeerRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.addPeer(
                req.name(), req.address(), req.fingerprint(), req.tokenFile(), req.autoAttachSource()));
    }

    @GetMapping("/peers/{name}/status")
    public ObjectNode peerStatus(@PathVariable String name) {
        return invoke(() -> service.peerStatus(name));
    }

    @GetMapping("/peers/{name}/artifacts")
    public ObjectNode peerArtifacts(@PathVariable String name) {
        return invoke(() -> service.peerArtifacts(name));
    }

    @PostMapping("/peers/{name}/artifacts/transfer")
    public ObjectNode transferPeerArtifacts(@PathVariable String name,
                                            @RequestBody PeerArtifactTransferRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.transferPeerArtifacts(
                name, req.direction(), req.artifacts(), req.backend(), req.apply()));
    }

    @DeleteMapping("/peers/{name}")
    public ObjectNode removePeer(@PathVariable String name) {
        return invoke(() -> service.removePeer(name));
    }

    @GetMapping("/peers/listener")
    public ObjectNode peerListenerStatus() {
        return invoke(service::peerListenerStatus);
    }

    @PostMapping("/peers/listener/start")
    public ObjectNode startPeerListener(@RequestBody(required = false) StartPeerListenerRequest req) {
        String bind = req != null ? req.bind() : null;
        Integer port = req != null ? req.port() : null;
        List<String> comps = req != null ? req.components() : null;
        List<String> searchComps = req != null ? req.searchComponents() : null;
        boolean allowSearch = req == null || req.allowSearch() == null || req.allowSearch();
        boolean allowArtifacts = req != null && req.allowArtifacts();
        boolean allowDelete = req != null && req.allowDelete();
        boolean allowJudge = req != null && req.allowJudge();
        boolean autoInit = req == null || req.autoInit() == null || req.autoInit();
        boolean broadcast = req == null || req.broadcast() == null || req.broadcast();
        boolean allowModels = req != null && Boolean.TRUE.equals(req.allowModels());
        boolean allowProviders = req != null && Boolean.TRUE.equals(req.allowProviders());
        List<String> exposedProviders = req != null ? req.exposedProviders() : null;
        return invoke(() -> service.startPeerListener(
                bind, port, comps, searchComps,
                allowSearch, allowArtifacts, allowDelete, allowJudge, autoInit, broadcast,
                allowModels, allowProviders, exposedProviders));
    }

    @GetMapping("/local-models/status")
    public ObjectNode localModelsStatus() {
        return invoke(service::localModelsStatus);
    }

    @GetMapping("/local-models/list")
    public ObjectNode localModelsList() {
        return invoke(service::localModelsList);
    }

    @GetMapping("/local-models/search")
    public ObjectNode searchHuggingFaceModels(@RequestParam(required = false) String q,
                                              @RequestParam(defaultValue = "true") boolean ggufOnly,
                                              @RequestParam(required = false) Integer limit) {
        return invoke(() -> service.searchHuggingFaceModels(q, ggufOnly, limit));
    }

    @GetMapping("/local-models/inspect")
    public ObjectNode inspectHuggingFaceModel(@RequestParam String repository,
                                              @RequestParam(required = false) String revision) {
        return invoke(() -> service.inspectHuggingFaceModel(repository, revision));
    }

    @PostMapping("/local-models/download")
    public ObjectNode downloadLocalModel(@RequestBody LocalModelDownloadRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.downloadLocalModel(req.repository(), req.revision(), req.quant()));
    }

    @PostMapping("/local-models/downloads")
    public ObjectNode startLocalModelDownload(@RequestBody LocalModelDownloadRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.startLocalModelDownload(req.repository(), req.revision(), req.quant()));
    }

    @GetMapping("/local-models/downloads")
    public ObjectNode listLocalModelDownloads() {
        return invoke(service::listLocalModelDownloads);
    }

    @GetMapping(value = "/local-models/downloads/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLocalModelDownload(@PathVariable("jobId") String jobId) {
        SseEmitter emitter = new SseEmitter(0L);
        try {
            service.streamLocalModelDownload(jobId, emitter);
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        }
        return emitter;
    }

    @PostMapping("/local-models/downloads/{jobId}/cancel")
    public ObjectNode cancelLocalModelDownload(@PathVariable("jobId") String jobId) {
        return invoke(() -> service.cancelLocalModelDownload(jobId));
    }

    @PostMapping("/local-models/start")
    public ObjectNode startLocalModel(@RequestBody LocalModelStartRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.startLocalModel(
                req.modelId(), req.port(), req.viaStaging(),
                req.maxPrefillLength(), req.maxKvCacheLength(), req.prefillChunkSize()));
    }

    @PostMapping("/local-models/starts")
    public ObjectNode startLocalModelAsync(@RequestBody LocalModelStartRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.startLocalModelAsync(
                req.modelId(), req.port(), req.viaStaging(),
                req.maxPrefillLength(), req.maxKvCacheLength(), req.prefillChunkSize(), req.restart()));
    }

    @GetMapping("/local-models/starts")
    public ObjectNode listLocalModelStarts() {
        return invoke(service::listLocalModelStarts);
    }

    @GetMapping(value = "/local-models/starts/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLocalModelStart(@PathVariable("jobId") String jobId) {
        SseEmitter emitter = new SseEmitter(0L);
        try {
            service.streamLocalModelStart(jobId, emitter);
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        }
        return emitter;
    }

    @PostMapping("/local-models/starts/{jobId}/cancel")
    public ObjectNode cancelLocalModelStart(@PathVariable("jobId") String jobId) {
        return invoke(() -> service.cancelLocalModelStart(jobId));
    }

    @GetMapping("/local-models/config")
    public ObjectNode localModelsConfig(@RequestParam(required = false) String modelId) {
        return invoke(() -> service.getLocalModelRuntimeConfig(modelId));
    }

    @PostMapping("/local-models/config")
    public ObjectNode updateLocalModelsConfig(@RequestBody LocalModelRuntimeConfigRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.updateLocalModelRuntimeConfig(
                req.modelId(), req.maxPrefillLength(), req.maxKvCacheLength(),
                req.prefillChunkSize(), req.reset(),
                req.maxStreams(), req.pagedKvBlockSize(), req.failClosedMemoryAdmission(),
                req.decodePipelineDepth(), req.pagedKvAttention(),
                req.maxQueueDepth(), req.enableNgramSpeculation(), req.enableKvPreemption(),
                req.enableKvHostSwap(), req.enablePersistentPrefixCache(),
                req.kvCacheQuantFormat(), req.activeKvQuantFormat(),
                req.enableAsyncDetokenization(), req.enableRuntimeLoraHooks(),
                req.idleUnloadMinutes(), req.maxResidentServers(), req.maxNewTokens(),
                req.speculativeDrafter(), req.maxSpeculativeTokens(),
                req.draftModelPath(), req.decodeStrategy(), req.mtpHeadPath()));
    }

    public record LocalModelAdapterLoadRequest(String modelId, String adapterId, String path) {}

    @GetMapping("/local-models/adapters")
    public ObjectNode listLocalModelAdapters(@RequestParam(required = false) String modelId) {
        return invoke(() -> service.listLocalModelAdapters(modelId));
    }

    @PostMapping("/local-models/adapters")
    public ObjectNode loadLocalModelAdapter(@RequestBody LocalModelAdapterLoadRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.loadLocalModelAdapter(req.modelId(), req.adapterId(), req.path()));
    }

    @DeleteMapping("/local-models/adapters/{adapterId}")
    public ObjectNode unloadLocalModelAdapter(@PathVariable("adapterId") String adapterId,
                                              @RequestParam(required = false) String modelId) {
        return invoke(() -> service.unloadLocalModelAdapter(modelId, adapterId));
    }

    @GetMapping("/local-models/diagnostics")
    public ObjectNode localModelsDiagnostics() {
        return invoke(service::getLocalModelDiagnostics);
    }

    @PostMapping("/local-models/diagnostics")
    public ObjectNode updateLocalModelsDiagnostics(@RequestBody LocalModelDiagnosticsRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.updateLocalModelDiagnostics(
                req.dspDiagnostics(), req.dspDiagnosticsLevel(),
                req.opTiming(), req.tritonVerbose(),
                req.debug(), req.verbose(),
                req.javacppLoggerDebug(), req.servingLogLevel(), req.reset()));
    }

    @PostMapping("/local-models/stop")
    public ObjectNode stopLocalModel(@RequestBody LocalModelActionRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.stopLocalModel(req.modelId()));
    }

    @PostMapping("/local-models/stop-all")
    public ObjectNode stopAllLocalModels() {
        return invoke(service::stopAllLocalModels);
    }

    @PostMapping("/local-models/restart")
    public ObjectNode restartLocalModels(@RequestBody(required = false) LocalModelActionRequest req) {
        String modelId = req == null ? null : req.modelId();
        return invoke(() -> service.restartLocalModels(modelId));
    }

    @PostMapping("/local-models/remove")
    public ObjectNode removeLocalModel(@RequestBody LocalModelActionRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.removeLocalModel(req.modelId()));
    }

    @GetMapping("/peers/models")
    public ObjectNode peerModels(@RequestParam(required = false) String peer) {
        return invoke(() -> service.peerModels(peer));
    }

    @PostMapping("/peers/listener/stop")
    public ObjectNode stopPeerListener() {
        return invoke(service::stopPeerListener);
    }

    @GetMapping("/blob-stores")
    public ObjectNode listBlobStores() {
        return invoke(service::listBlobStores);
    }

    @PostMapping("/blob-stores")
    public ObjectNode addBlobStore(@RequestBody AddBlobStoreRequest req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body required");
        return invoke(() -> service.addBlobStore(
                req.name(), req.provider(), req.localPath(), req.endpoint(),
                req.bucket(), req.region(), req.prefix(), req.fingerprint(),
                req.secretFile(), req.useEnvCredentials(), req.readOnly(), req.autoAttachSource()));
    }

    @PostMapping("/blob-stores/{name}/test")
    public ObjectNode testBlobStore(@PathVariable String name) {
        return invoke(() -> service.testBlobStore(name));
    }

    @DeleteMapping("/blob-stores/{name}")
    public ObjectNode removeBlobStore(@PathVariable String name) {
        return invoke(() -> service.removeBlobStore(name));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ObjectNode> handleStatusException(ResponseStatusException ex) {
        String reason = ex.getReason() != null && !ex.getReason().isBlank()
                ? ex.getReason()
                : ex.getStatusCode().toString();
        ObjectNode body = JsonUtils.standardMapper().createObjectNode()
                .put("ok", false)
                .put("status", ex.getStatusCode().value())
                .put("error", reason)
                .put("message", reason);
        return ResponseEntity.status(ex.getStatusCode()).body(body);
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    /**
     * Runs an endpoint scoped to the request's {@value #PROJECT_PARAM} query parameter (an absolute
     * project directory), which project-scoped sources such as {@code github-repo} live under.
     */
    private ObjectNode invoke(Action action) {
        try {
            return service.withProject(requestProject(), action::run);
        } catch (IllegalArgumentException bad) {
            log.warn("Sources/Peers validation error (400): {}", bad.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        } catch (IOException io) {
            log.warn("Sources/Peers backend error (502): {}", io.getMessage(), io);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, io.getMessage(), io);
        }
    }

    private static String requestProject() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return attrs.getRequest().getParameter(PROJECT_PARAM);
        }
        return null;
    }
}
