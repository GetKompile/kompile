/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reusable local audio transcription CLI command shared across Kompile and all downstream
 * spins (Kronicle, Krucible, Elthoria).
 *
 * <p>Resolves the active {@code speech} model slot dynamically via
 * {@link LocalModelBootstrapService} (no hardcoded model constants), uses
 * {@code kompile-loader-audio} ({@code WhisperTranscriptionService}) when installed, and
 * falls back cleanly to {@code KOMPILE_STT_COMMAND} / {@code whisper-cli} / {@code whisper}
 * on {@code PATH}.</p>
 */
@CommandLine.Command(
        name = "audio",
        mixinStandardHelpOptions = true,
        description = "Transcribe local audio/video files using the configured speech model slot or STT command.",
        subcommands = {
                AudioCommand.Transcribe.class
        })
public final class AudioCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern WHISPER_TIMESTAMP_LINE = Pattern.compile(
            "^\\[(\\d{2}:)?(\\d{2}):(\\d{2}(?:\\.\\d+)?)\\s*-->\\s*(\\d{2}:)?(\\d{2}):(\\d{2}(?:\\.\\d+)?)\\]\\s*(.+)$");

    public record Segment(double startSeconds, double endSeconds, String text) { }

    public record TranscriptionResult(
            boolean ok,
            String text,
            List<Segment> segments,
            String model,
            String backend,
            String error) {

        public ObjectNode toJson() {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("ok", ok);
            if (text != null) node.put("text", text);
            ArrayNode segs = node.putArray("segments");
            if (segments != null) {
                for (Segment s : segments) {
                    ObjectNode sn = segs.addObject();
                    sn.put("startSeconds", s.startSeconds());
                    sn.put("endSeconds", s.endSeconds());
                    sn.put("text", s.text());
                }
            }
            if (model != null && !model.isBlank()) node.put("model", model);
            if (backend != null && !backend.isBlank()) node.put("backend", backend);
            if (error != null && !error.isBlank()) node.put("error", error);
            return node;
        }
    }

    @FunctionalInterface
    interface CommandRunner {
        CommandOutcome run(List<String> command, int timeoutSeconds) throws IOException, InterruptedException;
    }

    record CommandOutcome(int exitCode, String stdout, String stderr) { }

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.err);
        return 0;
    }

    @CommandLine.Command(
            name = "transcribe",
            mixinStandardHelpOptions = true,
            description = "Transcribe an audio/video file locally and emit text or structured JSON with timestamped segments.")
    public static final class Transcribe implements Callable<Integer> {

        @CommandLine.Parameters(index = "0", description = "Path to the audio or video file to transcribe.")
        private Path audioFile;

        @CommandLine.Option(names = "--model",
                description = "Optional model path or HuggingFace/slot reference (defaults to workspace speech slot).")
        private String model;

        @CommandLine.Option(names = "--workspace",
                description = "Workspace directory containing config/model-presets.json / model-selections.json.")
        private Path workspace;

        @CommandLine.Option(names = "--timeout", defaultValue = "300",
                description = "Transcription timeout in seconds (default: ${DEFAULT-VALUE}).")
        private int timeoutSeconds = 300;

        @CommandLine.Option(names = "--json",
                description = "Emit structured JSON ({ok, text, segments, model, backend}).")
        private boolean json;

        @Override
        public Integer call() {
            Path effectiveWorkspace = workspace != null
                    ? workspace.toAbsolutePath().normalize()
                    : Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
            Path kompileHome = KompileHome.homeDirectory().toPath();
            Path installRoot = KompileHome.installDirectory().toPath();
            LocalModelBootstrapService bootstrap = new LocalModelBootstrapService(kompileHome, installRoot);
            TranscriptionResult result = transcribe(
                    audioFile, model, effectiveWorkspace, timeoutSeconds,
                    bootstrap, System.getenv("KOMPILE_STT_COMMAND"), AudioCommand::runProcess,
                    kompileHome, installRoot);
            if (json) {
                System.out.println(result.toJson().toPrettyString());
            } else if (result.ok()) {
                System.out.println(result.text());
            } else {
                System.err.println("Error: " + result.error());
            }
            return result.ok() ? 0 : 1;
        }
    }

    public record ResolvedLocalTranscriptionModel(
            String modelId,
            String engine,
            Path modelPath,
            String source
    ) { }

    /**
     * Discover locally downloaded STT models (Whisper, Parakeet TDT, Conformer/Wav2Vec2/HuBERT/SenseVoice CTC,
     * Moonshine, ZONOS3-Small) from {@code registry.json}, {@code models/audio-transcription/*}, and
     * ZONOS3 directories under {@code models/audio-synthesis/*} (pure filesystem/JSON, zero ML deps).
     */
    public static List<ResolvedLocalTranscriptionModel> listLocalTranscriptionModels(Path kompileHome, Path installRoot) {
        Map<String, ResolvedLocalTranscriptionModel> byId = new LinkedHashMap<>();
        List<Path> modelRoots = new ArrayList<>();
        if (kompileHome != null) {
            modelRoots.add(kompileHome.resolve("models").toAbsolutePath().normalize());
        }
        if (installRoot != null) {
            Path installModels = installRoot.resolve("models").toAbsolutePath().normalize();
            if (!modelRoots.contains(installModels)) {
                modelRoots.add(installModels);
            }
        }
        for (Path modelsRoot : modelRoots) {
            Path registryFile = modelsRoot.resolve("registry.json");
            if (Files.isRegularFile(registryFile)) {
                try {
                    JsonNode root = MAPPER.readTree(Files.readString(registryFile, StandardCharsets.UTF_8));
                    JsonNode modelsNode = root.path("models");
                    if (modelsNode.isObject()) {
                        var fields = modelsNode.fields();
                        while (fields.hasNext()) {
                            var entry = fields.next();
                            String id = entry.getKey();
                            JsonNode node = entry.getValue();
                            if (node == null || !node.isObject()) continue;
                            String type = node.path("type").asText("").trim().toLowerCase(Locale.ROOT);
                            boolean isStt = "audio_transcription".equals(type) || "audio-transcription".equals(type)
                                    || "stt".equals(type) || "asr".equals(type);
                            if (!isStt) continue;
                            String relPath = node.path("path").asText("").trim();
                            Path dir = relPath.isEmpty()
                                    ? modelsRoot.resolve(id).normalize()
                                    : (Path.of(relPath).isAbsolute() ? Path.of(relPath).normalize() : modelsRoot.resolve(relPath).normalize());
                            if (Files.exists(dir)) {
                                byId.putIfAbsent(id.toLowerCase(Locale.ROOT),
                                        new ResolvedLocalTranscriptionModel(id, inferSttEngine(id, dir), dir, "registry"));
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Keep listing resilient
                }
            }
            Path sttDir = modelsRoot.resolve("audio-transcription");
            if (Files.isDirectory(sttDir)) {
                try (Stream<Path> children = Files.list(sttDir)) {
                    children.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(child -> {
                                if (isTranscriptionModelArtifact(child)) {
                                    String id = child.getFileName().toString();
                                    byId.putIfAbsent(id.toLowerCase(Locale.ROOT),
                                            new ResolvedLocalTranscriptionModel(
                                                    id, inferSttEngine(id, child), child.toAbsolutePath().normalize(), "local-dir"));
                                }
                            });
                } catch (IOException ignored) {
                    // Keep listing resilient
                }
            }
            // ZONOS3-Small under audio-synthesis/* is bidirectional (TTS + ASR)
            Path synthDir = modelsRoot.resolve("audio-synthesis");
            if (Files.isDirectory(synthDir)) {
                try (Stream<Path> children = Files.list(synthDir)) {
                    children.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(child -> {
                                Path zonosDir = LocalAudioSynthesisService.resolveZonos3Dir(child);
                                if (zonosDir != null) {
                                    String id = child.getFileName().toString();
                                    byId.putIfAbsent(id.toLowerCase(Locale.ROOT),
                                            new ResolvedLocalTranscriptionModel(id, "zonos3", zonosDir, "local-dir"));
                                }
                            });
                } catch (IOException ignored) {
                    // Keep listing resilient
                }
            }
        }
        return List.copyOf(byId.values());
    }

    public static Optional<ResolvedLocalTranscriptionModel> resolveLocalTranscriptionModel(
            Path kompileHome, Path installRoot, String requestedModelId) {
        String cleanId = requestedModelId == null ? "" : requestedModelId.trim();
        if (cleanId.isEmpty()) {
            List<ResolvedLocalTranscriptionModel> discovered = listLocalTranscriptionModels(kompileHome, installRoot);
            return discovered.isEmpty() ? Optional.empty() : Optional.of(discovered.get(0));
        }
        Path direct = Path.of(cleanId);
        if (Files.exists(direct)) {
            Path norm = direct.toAbsolutePath().normalize();
            Path zonosDir = LocalAudioSynthesisService.resolveZonos3Dir(norm);
            Path target = zonosDir != null ? zonosDir : norm;
            return Optional.of(new ResolvedLocalTranscriptionModel(
                    cleanId, inferSttEngine(cleanId, target), target, "direct-path"));
        }
        String sanitized = cleanId.replace('/', '_');
        for (ResolvedLocalTranscriptionModel candidate : listLocalTranscriptionModels(kompileHome, installRoot)) {
            if (candidate.modelId().equalsIgnoreCase(cleanId)
                    || candidate.modelId().equalsIgnoreCase(sanitized)) {
                return Optional.of(candidate);
            }
        }
        List<Path> modelRoots = new ArrayList<>();
        if (kompileHome != null) {
            modelRoots.add(kompileHome.resolve("models").toAbsolutePath().normalize());
        }
        if (installRoot != null) {
            Path installModels = installRoot.resolve("models").toAbsolutePath().normalize();
            if (!modelRoots.contains(installModels)) {
                modelRoots.add(installModels);
            }
        }
        for (Path modelsRoot : modelRoots) {
            for (Path candidate : List.of(
                    modelsRoot.resolve("audio-transcription").resolve(cleanId),
                    modelsRoot.resolve("audio-transcription").resolve(sanitized),
                    modelsRoot.resolve("audio-synthesis").resolve(cleanId),
                    modelsRoot.resolve("audio-synthesis").resolve(sanitized),
                    modelsRoot.resolve(cleanId),
                    modelsRoot.resolve(sanitized))) {
                if (Files.exists(candidate)) {
                    Path norm = candidate.toAbsolutePath().normalize();
                    Path zonosDir = LocalAudioSynthesisService.resolveZonos3Dir(norm);
                    Path target = zonosDir != null ? zonosDir : norm;
                    if (zonosDir != null || isTranscriptionModelArtifact(target)) {
                        return Optional.of(new ResolvedLocalTranscriptionModel(
                                cleanId, inferSttEngine(cleanId, target), target, "local-dir"));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static boolean isTranscriptionModelArtifact(Path path) {
        if (path == null || !Files.exists(path)) {
            return false;
        }
        if (Files.isRegularFile(path)) {
            String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return lower.endsWith(".onnx") || lower.endsWith(".bin") || lower.endsWith(".gguf")
                    || lower.endsWith(".sd") || lower.endsWith(".sdz");
        }
        if (LocalAudioSynthesisService.resolveZonos3Dir(path) != null) {
            return true;
        }
        try (Stream<Path> walk = Files.walk(path, 2)) {
            return walk.filter(Files::isRegularFile).anyMatch(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.endsWith(".onnx") || n.endsWith(".safetensors") || n.endsWith(".sd") || n.endsWith(".sdz");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String inferSttEngine(String id, Path path) {
        if (LocalAudioSynthesisService.resolveZonos3Dir(path) != null) {
            return "zonos3";
        }
        String combined = (id + " " + (path != null ? path.getFileName().toString() : "")).toLowerCase(Locale.ROOT);
        if (combined.contains("zonos")) return "zonos3";
        if (combined.contains("parakeet") || combined.contains("tdt")) return "parakeet";
        if (combined.contains("moonshine")) return "moonshine";
        if (combined.contains("conformer") || combined.contains("wav2vec") || combined.contains("hubert")
                || combined.contains("sensevoice")) return "ctc";
        if (combined.contains("whisper")) return "whisper";
        return "samediff-audio";
    }

    static TranscriptionResult transcribe(
            Path audioFile,
            String explicitModel,
            Path workspace,
            int timeoutSeconds,
            LocalModelBootstrapService bootstrap,
            String sttCommandEnv,
            CommandRunner runner) {
        return transcribe(audioFile, explicitModel, workspace, timeoutSeconds,
                bootstrap, sttCommandEnv, runner, null, null);
    }

    static TranscriptionResult transcribe(
            Path audioFile,
            String explicitModel,
            Path workspace,
            int timeoutSeconds,
            LocalModelBootstrapService bootstrap,
            String sttCommandEnv,
            CommandRunner runner,
            Path kompileHome,
            Path installRoot) {
        if (audioFile == null || !Files.isRegularFile(audioFile)) {
            return new TranscriptionResult(false, "", List.of(), explicitModel, "none",
                    "Audio file not found: " + audioFile);
        }
        Path normalizedAudio = audioFile.toAbsolutePath().normalize();

        String resolvedModelRef = explicitModel;
        Path resolvedModelPath = null;
        if (resolvedModelRef != null && !resolvedModelRef.isBlank()) {
            Optional<ResolvedLocalTranscriptionModel> resolved =
                    resolveLocalTranscriptionModel(kompileHome, installRoot, resolvedModelRef.trim());
            if (resolved.isPresent()) {
                resolvedModelRef = resolved.get().modelId();
                resolvedModelPath = resolved.get().modelPath();
            }
        } else {
            if (bootstrap != null) {
                Optional<LocalModelBootstrapService.ResolvedSlot> slot =
                        bootstrap.resolveActiveSlot(workspace, "speech", "audio", "stt");
                if (slot.isPresent()) {
                    resolvedModelRef = slot.get().selectedRef();
                    resolvedModelPath = slot.get().localPath();
                }
            }
            if (resolvedModelPath == null && (kompileHome != null || installRoot != null)) {
                Optional<ResolvedLocalTranscriptionModel> autoModel =
                        resolveLocalTranscriptionModel(kompileHome, installRoot, null);
                if (autoModel.isPresent()) {
                    resolvedModelRef = autoModel.get().modelId();
                    resolvedModelPath = autoModel.get().modelPath();
                }
            }
        }

        // 1. Prefer Kompile's in-process samediff-audio SpeechTranscriberLoader / WhisperTranscriptionService
        //    when local-runtime is on the classpath and a local model file OR ONNX/safetensors directory exists.
        if (resolvedModelPath != null && Files.exists(resolvedModelPath)) {
            Optional<TranscriptionResult> inProcess =
                    tryWhisperLoader(normalizedAudio, resolvedModelPath, resolvedModelRef);
            if (inProcess.isPresent()) {
                return inProcess.get();
            }
        }

        // 2. Fallback to configured KOMPILE_STT_COMMAND or whisper-cli / whisper on PATH.
        String sttCmd = (sttCommandEnv != null && !sttCommandEnv.isBlank())
                ? sttCommandEnv.trim()
                : detectSttBinaryOnPath(runner);
        if (sttCmd == null || sttCmd.isBlank()) {
            return new TranscriptionResult(false, "", List.of(), resolvedModelRef, "none",
                    "No local audio transcription engine available. Install local-runtime + bootstrap the speech slot "
                            + "('kompile local-models bootstrap --slot speech') or install whisper-cli/whisper and set KOMPILE_STT_COMMAND.");
        }

        String effectiveCmd = sttCmd;
        if (resolvedModelPath != null
                && !effectiveCmd.contains("--model")
                && !effectiveCmd.contains(" -m ")) {
            String base = effectiveCmd.split("\\s+")[0].toLowerCase(Locale.ROOT);
            if (base.contains("whisper")) {
                effectiveCmd = effectiveCmd + " --model '"
                        + resolvedModelPath.toString().replace("'", "'\"'\"'") + "'";
            }
        }
        String fullCmd = effectiveCmd + " '" + normalizedAudio.toString().replace("'", "'\"'\"'") + "'";
        try {
            CommandOutcome outcome = runner.run(List.of("sh", "-c", fullCmd), Math.max(10, timeoutSeconds));
            if (outcome.exitCode() != 0) {
                return new TranscriptionResult(false, "", List.of(), resolvedModelRef, sttCmd.split("\\s+")[0],
                        "STT command failed (exit " + outcome.exitCode() + "): "
                                + (outcome.stderr().isBlank() ? outcome.stdout() : outcome.stderr()));
            }
            List<Segment> segments = parseWhisperSegments(outcome.stdout());
            String text = segments.isEmpty()
                    ? outcome.stdout().trim()
                    : String.join(" ", segments.stream().map(Segment::text).toList()).trim();
            return new TranscriptionResult(true, text, segments, resolvedModelRef, sttCmd.split("\\s+")[0], null);
        } catch (Exception e) {
            return new TranscriptionResult(false, "", List.of(), resolvedModelRef, sttCmd.split("\\s+")[0],
                    "Audio transcription failed: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    private static Optional<TranscriptionResult> tryWhisperLoader(
            Path audioFile, Path modelPath, String modelRef) {
        // First try samediff-audio SpeechTranscriberLoader directly (supports Whisper, Parakeet TDT,
        // Conformer/Wav2Vec2/HuBERT CTC, Moonshine, ZONOS3-Small without requiring kompile-loader-audio).
        try {
            Class<?> loaderClass = Class.forName("org.eclipse.deeplearning4j.audio.transcription.SpeechTranscriberLoader");
            Method loadMethod = loaderClass.getMethod("load", Path.class);
            Object transcriber = loadMethod.invoke(null, modelPath);
            if (transcriber != null) {
                try {
                    Method transcribe = transcriber.getClass().getMethod("transcribe", Path.class);
                    Object raw = transcribe.invoke(transcriber, audioFile);
                    Optional<TranscriptionResult> converted = convertReflectiveResult(raw, modelRef, "samediff-audio");
                    if (converted.isPresent()) {
                        return converted;
                    }
                } finally {
                    if (transcriber instanceof AutoCloseable c) {
                        try { c.close(); } catch (Exception ignored) { }
                    }
                }
            }
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            // Fall through to kompile-loader-audio if samediff-audio isn't directly on classpath.
        } catch (Exception e) {
            Throwable root = (e instanceof InvocationTargetException ite && ite.getCause() != null)
                    ? ite.getCause() : e;
            String msg = root.getMessage() != null ? root.getMessage() : root.toString();
            // Only fall through to WhisperTranscriptionService if this isn't a hard runtime error on a known directory
            if (Files.isDirectory(modelPath)) {
                return Optional.of(new TranscriptionResult(
                        false, "", List.of(), modelRef, "samediff-audio",
                        "samediff-audio transcription failed: " + msg));
            }
        }

        try {
            Class<?> svcClass = Class.forName("ai.kompile.loader.audio.WhisperTranscriptionService");
            Method fromFile = svcClass.getMethod("fromLocalFile", Path.class);
            Object svc = fromFile.invoke(null, modelPath);
            try {
                Method transcribe = svcClass.getMethod("transcribe", Path.class);
                Object raw = transcribe.invoke(svc, audioFile);
                return convertReflectiveResult(raw, modelRef, "kompile-loader-audio");
            } finally {
                if (svc instanceof AutoCloseable c) {
                    try { c.close(); } catch (Exception ignored) { }
                }
            }
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            // Optional local-runtime audio loader not on classpath.
        } catch (Exception ignored) {
            // Fall through to external STT command if available.
        }
        return Optional.empty();
    }

    private static Optional<TranscriptionResult> convertReflectiveResult(
            Object raw, String modelRef, String backendName) {
        if (raw == null) {
            return Optional.empty();
        }
        try {
            Method getText = raw.getClass().getMethod("getText");
            String text = String.valueOf(getText.invoke(raw)).trim();
            List<Segment> segs = new ArrayList<>();
            try {
                Method getSegments = raw.getClass().getMethod("getSegments");
                Object rawSegs = getSegments.invoke(raw);
                if (rawSegs instanceof Iterable<?> iter) {
                    for (Object s : iter) {
                        double start = ((Number) s.getClass().getMethod("getStartSeconds").invoke(s)).doubleValue();
                        double end = ((Number) s.getClass().getMethod("getEndSeconds").invoke(s)).doubleValue();
                        String segText = String.valueOf(s.getClass().getMethod("getText").invoke(s)).trim();
                        if (!segText.isEmpty()) segs.add(new Segment(start, end, segText));
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                // Segments optional if loader returns text-only result.
            }
            return Optional.of(new TranscriptionResult(
                    true, text, List.copyOf(segs), modelRef, backendName, null));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    static List<Segment> parseWhisperSegments(String output) {
        if (output == null || output.isBlank()) return List.of();
        List<Segment> out = new ArrayList<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            Matcher m = WHISPER_TIMESTAMP_LINE.matcher(line);
            if (m.matches()) {
                double start = parseTimestamp(m.group(1), m.group(2), m.group(3));
                double end = parseTimestamp(m.group(4), m.group(5), m.group(6));
                String text = m.group(7).trim();
                if (!text.isEmpty()) {
                    out.add(new Segment(start, end, text));
                }
            }
        }
        return List.copyOf(out);
    }

    private static double parseTimestamp(String hoursOpt, String minutes, String seconds) {
        int h = (hoursOpt == null || hoursOpt.isBlank()) ? 0 : Integer.parseInt(hoursOpt.replace(":", ""));
        int min = Integer.parseInt(minutes);
        double sec = Double.parseDouble(seconds);
        return h * 3600.0 + min * 60.0 + sec;
    }

    private static String detectSttBinaryOnPath(CommandRunner runner) {
        String finder = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "where" : "which";
        for (String candidate : List.of("whisper-cli", "whisper")) {
            try {
                CommandOutcome check = runner.run(List.of(finder, candidate), 5);
                if (check.exitCode() == 0 && !check.stdout().isBlank()) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // Try next binary
            }
        }
        return null;
    }

    private static CommandOutcome runProcess(List<String> command, int timeoutSeconds)
            throws IOException, InterruptedException {
        Process proc = new ProcessBuilder(command).start();
        try {
            boolean done = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!done) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
                return new CommandOutcome(124, "", "Timed out after " + timeoutSeconds + "s");
            }
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            return new CommandOutcome(proc.exitValue(), stdout, stderr);
        } finally {
            if (proc.isAlive()) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
            }
        }
    }
}
