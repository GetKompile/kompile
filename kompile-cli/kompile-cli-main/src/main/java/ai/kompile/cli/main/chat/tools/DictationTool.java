/*
 *   Copyright 2025 Kompile Inc.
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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.models.LocalModelBootstrapService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * Voice/dictation input tool. Delegates to a configurable STT (speech-to-text)
 * command for transcription. Supports whisper.cpp, Vosk, system dictation, etc.
 * Inspired by jcode's dictation support.
 *
 * Configure via KOMPILE_STT_COMMAND env var or kompile config.
 * Example: KOMPILE_STT_COMMAND="whisper --model base.en --output-txt"
 */
public class DictationTool implements CliTool {

    private static final String DEFAULT_STT_COMMAND = "whisper";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    @Override
    public String id() { return "dictation"; }

    @Override
    public String description() {
        return "Voice/dictation input via speech-to-text. Actions: "
             + "'listen' starts recording and transcribes (requires microphone), "
             + "'transcribe' transcribes an existing audio file, "
             + "'status' checks STT availability, "
             + "'configure' sets the STT command. "
             + "Requires a STT tool installed (whisper.cpp, Vosk, etc). "
             + "Set KOMPILE_STT_COMMAND env var to configure.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "Action: listen, transcribe, status, configure");

        ObjectNode audioFile = props.putObject("audio_file");
        audioFile.put("type", "string");
        audioFile.put("description", "Path to audio file (for transcribe action)");

        ObjectNode duration = props.putObject("duration_seconds");
        duration.put("type", "integer");
        duration.put("description", "Recording duration in seconds (for listen, default 10)");

        ObjectNode sttCommand = props.putObject("stt_command");
        sttCommand.put("type", "string");
        sttCommand.put("description", "STT command to configure (for configure action)");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "bash"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Dictation/speech-to-text");

        String action = params.path("action").asText("");
        String sttCmd = System.getenv().getOrDefault("KOMPILE_STT_COMMAND", DEFAULT_STT_COMMAND);

        switch (action) {
            case "status": {
                return checkSttAvailability(sttCmd, context);
            }

            case "listen": {
                int duration = params.path("duration_seconds").asInt(10);
                return recordAndTranscribe(sttCmd, duration, context);
            }

            case "transcribe": {
                String audioFile = params.path("audio_file").asText("");
                if (audioFile.isEmpty()) return ToolResult.error("audio_file is required for transcribe action");
                return transcribeFile(sttCmd, audioFile, context);
            }

            case "configure": {
                String newCmd = params.path("stt_command").asText("");
                if (newCmd.isEmpty()) return ToolResult.error("stt_command is required for configure action");
                return ToolResult.success("dictation: configure",
                    "To configure STT, set the environment variable:\n"
                    + "  export KOMPILE_STT_COMMAND=\"" + newCmd + "\"\n"
                    + "Current command: " + sttCmd);
            }

            default:
                return ToolResult.error("Unknown action: " + action);
        }
    }

    private ToolResult checkSttAvailability(String sttCmd, ToolContext context) {
        String baseCmd = sttCmd.split(" ")[0];
        Optional<LocalModelBootstrapService.ResolvedSlot> speechSlot = resolveSpeechSlot(context);
        StringBuilder slotInfo = new StringBuilder();
        if (speechSlot.isPresent()) {
            LocalModelBootstrapService.ResolvedSlot slot = speechSlot.get();
            slotInfo.append("Configured speech model slot: ")
                    .append(slot.selectedRef())
                    .append(" [").append(slot.state()).append("]");
            if (slot.localPath() != null) {
                slotInfo.append(" (").append(slot.localPath()).append(")");
            } else if (slot.remediation() != null) {
                slotInfo.append(" — ").append(slot.remediation());
            }
            slotInfo.append("\n");
        }
        String finder = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? "where" : "which";
        try {
            Process proc = new ProcessBuilder(finder, baseCmd)
                .redirectErrorStream(true).start();
            String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            int rc = proc.waitFor();

            if (rc == 0) {
                // Also check for recording tools
                boolean hasArecord = checkCommand("arecord");
                boolean hasSox = checkCommand("sox");
                boolean hasFfmpeg = checkCommand("ffmpeg");

                StringBuilder sb = new StringBuilder();
                if (!slotInfo.isEmpty()) sb.append(slotInfo);
                sb.append("STT tool available: ").append(output).append("\n");
                sb.append("Recording tools:\n");
                sb.append("  arecord: ").append(hasArecord ? "available" : "not found").append("\n");
                sb.append("  sox/rec: ").append(hasSox ? "available" : "not found").append("\n");
                sb.append("  ffmpeg: ").append(hasFfmpeg ? "available" : "not found").append("\n");
                sb.append("\nReady for dictation: ").append(hasArecord || hasSox || hasFfmpeg ? "YES" : "NO (install arecord, sox, or ffmpeg)");
                return ToolResult.success("dictation: status", sb.toString());
            } else {
                return ToolResult.success("dictation: status",
                    slotInfo
                    + "STT tool '" + baseCmd + "' not found. Install it, set KOMPILE_STT_COMMAND, "
                    + "or bootstrap a local speech model with 'kompile local-models bootstrap --slot speech'.");
            }
        } catch (Exception e) {
            return ToolResult.error("Could not check STT availability: " + e.getMessage());
        }
    }

    private Optional<LocalModelBootstrapService.ResolvedSlot> resolveSpeechSlot(ToolContext context) {
        Path workspace = context != null && context.getWorkingDirectory() != null
                ? context.getWorkingDirectory() : null;
        return new LocalModelBootstrapService().resolveActiveSlot(workspace, "speech", "audio", "stt");
    }

    private ToolResult recordAndTranscribe(String sttCmd, int durationSeconds, ToolContext context) {
        File recording = null;
        Process recProc = null;
        try {
            recording = SessionTmpPaths.createTempFile("kompile-dictation-", ".wav").toFile();
            String tmpWav = recording.getAbsolutePath();
            List<String> recordCmd;
            if (checkCommand("arecord")) {
                recordCmd = List.of("arecord", "-f", "cd", "-t", "wav", "-d", String.valueOf(durationSeconds), tmpWav);
            } else if (checkCommand("sox")) {
                recordCmd = List.of("rec", "-r", "16000", "-c", "1", tmpWav, "trim", "0", String.valueOf(durationSeconds));
            } else if (checkCommand("ffmpeg")) {
                recordCmd = List.of("ffmpeg", "-f", "pulse", "-i", "default", "-t", String.valueOf(durationSeconds), "-y", tmpWav);
            } else {
                return ToolResult.error("No recording tool found. Install arecord, sox, or ffmpeg.");
            }

            recProc = new ProcessBuilder(recordCmd).start();
            boolean finished = recProc.waitFor(durationSeconds + 5, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                return ToolResult.error("Recording timed out");
            }
            if (recProc.exitValue() != 0) {
                return ToolResult.error("Recording failed (exit " + recProc.exitValue() + ")");
            }

            ToolResult result = transcribeFile(sttCmd, tmpWav, context);
            // Only caller-owned transcribe inputs remain available after this operation.
            Map<String, Object> metadata = new LinkedHashMap<>(result.getMetadata());
            metadata.remove("audio_file");
            return new ToolResult(result.getTitle(), result.getOutput(), metadata, result.isError());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Recording interrupted");
        } catch (Exception e) {
            return ToolResult.error("Recording failed: " + e.getMessage());
        } finally {
            stopProcess(recProc);
            if (recording != null && !recording.delete() && recording.exists()) {
                recording.deleteOnExit();
            }
        }
    }

    private ToolResult transcribeFile(String sttCmd, String audioFile, ToolContext context) {
        Process proc = null;
        try {
            String effectiveCmd = sttCmd;
            Optional<LocalModelBootstrapService.ResolvedSlot> speechSlot = resolveSpeechSlot(context);
            if (speechSlot.isPresent()
                    && speechSlot.get().localPath() != null
                    && !effectiveCmd.contains("--model")
                    && !effectiveCmd.contains(" -m ")) {
                String baseCmd = effectiveCmd.split("\\s+")[0].toLowerCase(Locale.ROOT);
                if (baseCmd.contains("whisper")) {
                    String modelArg = speechSlot.get().localPath().toString().replace("'", "'\"'\"'");
                    effectiveCmd = effectiveCmd + " --model '" + modelArg + "'";
                }
            }
            // The command is configurable shell syntax; quote only the input path.
            String fullCmd = effectiveCmd + " '" + audioFile.replace("'", "'\"'\"'") + "'";
            proc = new ProcessBuilder("sh", "-c", fullCmd).start();
            boolean finished = proc.waitFor(DEFAULT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return ToolResult.error("Transcription timed out after " + DEFAULT_TIMEOUT_SECONDS + "s");
            }

            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            String stderr = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();

            if (proc.exitValue() != 0) {
                return ToolResult.error("Transcription failed (exit " + proc.exitValue() + "): " + stderr);
            }

            if (stdout.isEmpty()) {
                return ToolResult.success("dictation: transcribed", "(empty transcription -- no speech detected)");
            }

            return ToolResult.success("dictation: transcribed", stdout,
                Map.of("audio_file", audioFile, "length", stdout.length()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Transcription interrupted");
        } catch (Exception e) {
            return ToolResult.error("Transcription failed: " + e.getMessage());
        } finally {
            stopProcess(proc);
        }
    }

    private static void stopProcess(Process process) {
        if (process == null || !process.isAlive()) return;
        process.descendants().forEach(child -> child.destroyForcibly());
        process.destroyForcibly();
        try {
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean checkCommand(String cmd) {
        String finder = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? "where" : "which";
        try {
            Process p = new ProcessBuilder(finder, cmd).redirectErrorStream(true).start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
