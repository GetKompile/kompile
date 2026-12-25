package ai.kompile.chat.local.android.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID

/**
 * App-private capture point for SameDiff DynamicShapePlan diagnostics.
 *
 * The importer and runtime workers execute sequentially during model preparation. Each worker
 * rotates the previous report before initializing ND4J, so importer evidence remains available
 * when runtime generation writes the active report.
 */
internal class DspDiagnosticsTraceLog(context: Context) {
    private val directory = File(context.applicationContext.filesDir, DIRECTORY)
    private val activeFile = File(directory, ACTIVE_FILE)

    fun prepareCapture(): File {
        require(directory.mkdirs() || directory.isDirectory) {
            "Android could not create the DSP diagnostics directory: ${directory.absolutePath}"
        }
        DspDiagnosticsExportPolicy.withCaptureLock(directory) {
            rotateLocked()
        }
        return activeFile
    }

    /** Starts a new user-chat capture without retaining reports from earlier turns. */
    fun resetForChat() {
        DspDiagnosticsExportPolicy.resetForChat(directory)
    }

    /** Removes every current, rotated, and shareable DSP diagnostic artifact. */
    fun clearAll() {
        DspDiagnosticsExportPolicy.clearAll(directory)
    }

    fun locationDescription(): String =
        "$LOG_RELATIVE_PATH (rotating backups .1 through .$MAX_BACKUP_FILES)"

    /**
     * Creates one immutable, share-only text file without materializing a native trace in heap.
     * The export contains the active capture followed by its rotating backups.
     */
    fun writeShareSnapshot(checkCancelled: () -> Unit = {}): File =
        DspDiagnosticsExportPolicy.writeShareSnapshot(directory, checkCancelled)

    /** Small metadata-only summary suitable for clipboard-oriented debug transcripts. */
    fun contentsDescription(): String = DspDiagnosticsExportPolicy.contentsDescription(directory)

    private fun rotateLocked() {
        for (index in MAX_BACKUP_FILES downTo 1) {
            val source = if (index == 1) {
                activeFile
            } else {
                File(directory, "$ACTIVE_FILE.${index - 1}")
            }
            val target = File(directory, "$ACTIVE_FILE.$index")
            if (target.exists()) target.delete()
            if (source.exists()) source.renameTo(target)
        }
    }

    companion object {
        private const val DIRECTORY = DspDiagnosticsExportPolicy.DIRECTORY
        private const val ACTIVE_FILE = DspDiagnosticsExportPolicy.ACTIVE_FILE
        private const val MAX_BACKUP_FILES = DspDiagnosticsExportPolicy.MAX_BACKUP_FILES

        internal const val LOG_RELATIVE_PATH =
            "files/diagnostics/dsp/dsp-diagnostics.json"
    }
}

/** Heap-bounded, JVM-testable file export policy for native DSP diagnostics. */
internal object DspDiagnosticsExportPolicy {
    const val DIRECTORY = "diagnostics/dsp"
    const val ACTIVE_FILE = "dsp-diagnostics.json"
    const val LOCK_FILE = "dsp-diagnostics.lock"
    const val MAX_BACKUP_FILES = 3
    const val SHARE_FILE_PREFIX = "dsp-diagnostics-export-"
    const val SHARE_FILE_SUFFIX = ".log"
    const val MAX_SHARE_FILES = 2
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MIN_FREE_BYTES_AFTER_EXPORT = 64L * 1024L * 1024L
    private const val EXPORT_METADATA_ALLOWANCE_BYTES = 1024L * 1024L

    private val processCaptureLock = Any()
    private val processExportLock = Any()

    private data class SourceDescription(val name: String, val length: Long)

    private data class OpenSource(
        val name: String,
        val length: Long,
        val input: FileInputStream,
    ) : Closeable {
        override fun close() = input.close()
    }

    fun resetForChat(directory: File) {
        withCaptureLock(directory) {
            resetCaptureLocked(directory)
        }
    }

    fun clearAll(directory: File) = synchronized(processExportLock) {
        withCaptureLock(directory) {
            resetCaptureLocked(directory)
            directory.listFiles { file ->
                file.isFile && file.name.startsWith(SHARE_FILE_PREFIX) &&
                    (file.name.endsWith(SHARE_FILE_SUFFIX) ||
                        file.name.endsWith("$SHARE_FILE_SUFFIX.tmp"))
            }.orEmpty().forEach { file ->
                check(file.delete()) {
                    "Unable to remove DSP diagnostics export: ${file.absolutePath}"
                }
            }
        }
    }

    private fun resetCaptureLocked(directory: File) {
        (1..MAX_BACKUP_FILES).forEach { index ->
            val backup = File(directory, "$ACTIVE_FILE.$index")
            check(!backup.exists() || backup.delete()) {
                "Unable to remove stale DSP diagnostics backup: ${backup.absolutePath}"
            }
        }
        FileOutputStream(File(directory, ACTIVE_FILE), false).use { output ->
            output.flush()
            output.fd.sync()
        }
    }

    fun contentsDescription(directory: File): String {
        val sources = sourceFiles(directory)
            .filter { file -> file.isFile && file.length() > 0L }
            .map { file -> SourceDescription(file.name, file.length()) }
        if (sources.isEmpty()) {
            return "DSP diagnostics trace is empty.\n" +
                "Location: files/$DIRECTORY/$ACTIVE_FILE"
        }
        return buildString {
            appendLine("DSP diagnostics are retained as files and omitted from clipboard text.")
            appendLine("Use Share DSP diagnostics file in Settings to export the complete trace.")
            sources.forEach { source ->
                appendLine("${source.name}: ${source.length} bytes")
            }
        }.trimEnd()
    }

    fun writeShareSnapshot(
        directory: File,
        checkCancelled: () -> Unit = {},
    ): File = synchronized(processExportLock) {
        require(directory.mkdirs() || directory.isDirectory) {
            "Android could not create the DSP diagnostics directory: ${directory.absolutePath}"
        }
        cleanupOldExports(directory, MAX_SHARE_FILES - 1)
        val sources = openSourceSnapshots(directory)
        try {
            checkFreeSpace(directory, sources)
            checkCancelled()
            val target = nextExportFile(directory)
            val temporary = File(directory, "${target.name}.tmp")
            try {
                FileOutputStream(temporary).use { output ->
                    writeUtf8(output, "DSP diagnostics trace export\n")
                    writeUtf8(output, "Location: files/$DIRECTORY/$ACTIVE_FILE\n")
                    writeUtf8(output, "Captured source files: ${sources.size}\n")
                    if (sources.isEmpty()) {
                        writeUtf8(output, "DSP diagnostics trace is empty.\n")
                    }
                    sources.forEach { source ->
                        checkCancelled()
                        writeUtf8(
                            output,
                            "\n=== ${source.name} (${source.length} bytes) ===\n"
                        )
                        copyPrefix(source, output, checkCancelled)
                        writeUtf8(output, "\n")
                    }
                    output.flush()
                    output.fd.sync()
                }
                checkCancelled()
                check(temporary.renameTo(target)) {
                    "Unable to publish the DSP diagnostics export atomically"
                }
                target.setLastModified(System.currentTimeMillis())
                cleanupOldExports(directory, MAX_SHARE_FILES, target)
                check(target.isFile) { "DSP diagnostics export was not created" }
                target
            } finally {
                if (temporary.exists()) temporary.delete()
            }
        } finally {
            sources.forEach { source -> runCatching { source.close() } }
        }
    }

    internal fun <T> withCaptureLock(directory: File, action: () -> T): T =
        synchronized(processCaptureLock) {
            require(directory.mkdirs() || directory.isDirectory) {
                "Android could not create the DSP diagnostics directory: ${directory.absolutePath}"
            }
            FileChannel.open(
                File(directory, LOCK_FILE).toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            ).use { channel ->
                channel.lock().use { action() }
            }
        }

    private fun openSourceSnapshots(directory: File): List<OpenSource> =
        withCaptureLock(directory) {
            val opened = ArrayList<OpenSource>(MAX_BACKUP_FILES + 1)
            try {
                sourceFiles(directory).forEach { file ->
                    if (!file.isFile) return@forEach
                    val input = FileInputStream(file)
                    val length = input.channel.size()
                    if (length > 0L) {
                        opened += OpenSource(file.name, length, input)
                    } else {
                        input.close()
                    }
                }
                opened
            } catch (failure: Throwable) {
                opened.forEach { source -> runCatching { source.close() } }
                throw failure
            }
        }

    private fun sourceFiles(directory: File): List<File> =
        listOf(File(directory, ACTIVE_FILE)) +
            (1..MAX_BACKUP_FILES).map { index -> File(directory, "$ACTIVE_FILE.$index") }

    private fun copyPrefix(
        source: OpenSource,
        output: OutputStream,
        checkCancelled: () -> Unit,
    ) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var remaining = source.length
        while (remaining > 0L) {
            checkCancelled()
            val requested = minOf(buffer.size.toLong(), remaining).toInt()
            val count = source.input.read(buffer, 0, requested)
            if (count < 0) break
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun checkFreeSpace(directory: File, sources: List<OpenSource>) {
        val sourceBytes = sources.fold(0L) { total, source -> saturatedAdd(total, source.length) }
        val required = saturatedAdd(
            saturatedAdd(sourceBytes, MIN_FREE_BYTES_AFTER_EXPORT),
            EXPORT_METADATA_ALLOWANCE_BYTES,
        )
        check(directory.usableSpace >= required) {
            "Not enough storage to export DSP diagnostics while preserving 64 MiB of free space"
        }
    }

    private fun nextExportFile(directory: File): File {
        while (true) {
            val name = SHARE_FILE_PREFIX + System.currentTimeMillis() + "-" +
                UUID.randomUUID() + SHARE_FILE_SUFFIX
            val candidate = File(directory, name)
            if (!candidate.exists()) return candidate
        }
    }

    private fun cleanupOldExports(
        directory: File,
        keep: Int,
        protected: File? = null,
    ) {
        val older = directory.listFiles { file ->
            file.isFile && file.name.startsWith(SHARE_FILE_PREFIX) &&
                file.name.endsWith(SHARE_FILE_SUFFIX) && file != protected
        }.orEmpty().sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }
        )
        val otherFilesToKeep = (keep - if (protected == null) 0 else 1).coerceAtLeast(0)
        older.drop(otherFilesToKeep).forEach { file -> file.delete() }
    }

    private fun saturatedAdd(left: Long, right: Long): Long =
        if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private fun writeUtf8(output: OutputStream, value: String) {
        output.write(value.toByteArray(StandardCharsets.UTF_8))
    }
}

enum class InferenceStageKind(val badge: String) {
    STARTING("STARTING"),
    MODEL_LOAD("MODEL LOAD"),
    DSP_COMPILE("DSP COMPILE"),
    PLAN_WARMUP("PLAN WARMUP"),
    PREFILL("PREFILL"),
    DECODE("DECODING"),
    TOOL("TOOL"),
    FINALIZING("FINALIZING"),
}

internal data class DspLiveActivity(
    val title: String,
    val detail: String? = null,
    val stage: InferenceStageKind = InferenceStageKind.STARTING,
    val promptTokens: Int? = null,
    val prefillCompletedTokens: Int? = null,
    val compiledShaders: Int = 0,
    val cachedShaders: Int = 0,
    val emittedTokens: Int = 0,
    val isAppSideEstimate: Boolean = false,
)

/**
 * Always-on, low-overhead (~200-byte) phase marker written by both the SDX runtime process and
 * libnd4j (`ND4J_SDX_LIVE_PHASE_FILE`) even when verbose DSP diagnostics are OFF.
 */
internal object DspLivePhaseFile {
    const val FILE_NAME = "live-phase.json"

    fun file(context: Context): File = File(
        File(context.applicationContext.filesDir, DspDiagnosticsExportPolicy.DIRECTORY),
        FILE_NAME
    )

    fun prepare(context: Context): File {
        val target = file(context)
        target.parentFile?.mkdirs()
        return target
    }

    fun reset(context: Context) {
        runCatching {
            val target = file(context)
            if (target.exists()) target.delete()
        }
    }

    fun writeStage(
        target: File,
        phase: String,
        detail: String? = null,
        source: String = "app",
        promptTokens: Int = 0,
        prefillDone: Int = 0,
        compiled: Int = 0,
        cached: Int = 0,
        pass: Int = 0,
        totalPasses: Int = 0,
        emittedTokens: Int = 0,
        maxTokens: Int = 0,
    ) {
        runCatching {
            target.parentFile?.mkdirs()
            val payload = buildString(192) {
                append("{\"phase\":\"")
                append(escapeJson(phase))
                append("\",\"source\":\"")
                append(escapeJson(source))
                append("\"")
                if (!detail.isNullOrBlank()) {
                    append(",\"detail\":\"")
                    append(escapeJson(detail))
                    append("\"")
                }
                if (promptTokens > 0) append(",\"prompt_tokens\":").append(promptTokens)
                if (prefillDone > 0) append(",\"prefill_done\":").append(prefillDone)
                if (compiled > 0) append(",\"compiled\":").append(compiled)
                if (cached > 0) append(",\"cached\":").append(cached)
                if (pass > 0) append(",\"pass\":").append(pass)
                if (totalPasses > 0) append(",\"total_passes\":").append(totalPasses)
                if (emittedTokens > 0) append(",\"emitted_tokens\":").append(emittedTokens)
                if (maxTokens > 0) append(",\"max_tokens\":").append(maxTokens)
                append(",\"ts_ms\":").append(System.currentTimeMillis())
                append('}')
            }
            val tmp = File(target.parentFile, "$FILE_NAME.tmp.${Process.myPid()}")
            tmp.writeText(payload, StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, StandardCharsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun escapeJson(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code >= 0x20) append(ch)
            }
        }
    }
}

/**
 * Lightweight, bounded-read inspector that translates always-on live phase markers, native
 * DSP/Vulkan/Metal/NNAPI trace milestones, and DSP compilation cache writes into clear live stages.
 */
internal object DspLiveActivityReader {
    private const val TAIL_BYTES = 12 * 1024L
    private const val ACTIVE_CACHE_WINDOW_MS = 6_000L
    private val SEGMENT_REGEX = Regex("""seg\[(\d+-\d+)\]""")
    private val CONVERGENCE_REGEX = Regex("""pass=(\d+/\d+)""")
    private val PREFILL_TOKENS_REGEX = Regex("""prompt_tokens=(\d+)""")
    private val VULKAN_OP_REGEX = Regex("""for op '([^']+)'""")
    private val JSON_STRING_FIELD = Regex(""""([a-z_]+)"\s*:\s*"((?:[^"\\]|\\.)*)"""")
    private val JSON_INT_FIELD = Regex(""""([a-z_]+)"\s*:\s*(-?\d+)""")

    fun inspect(
        diagnosticsFile: File,
        dspCacheRoot: File?,
        turnStartedAtMs: Long,
        livePhaseFile: File? = null,
    ): DspLiveActivity? {
        val nowMs = System.currentTimeMillis()
        val livePhase = livePhaseFile?.let { parseLivePhaseFile(it, turnStartedAtMs) }
        if (livePhase != null && !livePhase.isAppSideEstimate) {
            return livePhase
        }

        parseDiagnosticsTail(diagnosticsFile, turnStartedAtMs)?.let { diagActivity ->
            return if (diagActivity.promptTokens == null && livePhase?.promptTokens != null) {
                diagActivity.copy(promptTokens = livePhase.promptTokens)
            } else {
                diagActivity
            }
        }

        val cacheActivity = dspCacheRoot?.let {
            inspectRecentCacheActivity(
                root = it,
                turnStartedAtMs = turnStartedAtMs,
                activeWindowSinceMs = if (livePhase != null) nowMs - ACTIVE_CACHE_WINDOW_MS else turnStartedAtMs,
                promptTokens = livePhase?.promptTokens,
            )
        }
        if (cacheActivity != null) {
            return cacheActivity
        }

        return livePhase
    }

    internal fun parseLivePhaseFile(
        livePhaseFile: File,
        turnStartedAtMs: Long,
    ): DspLiveActivity? {
        if (!livePhaseFile.isFile || livePhaseFile.length() <= 0L) return null
        if (livePhaseFile.lastModified() < turnStartedAtMs - 1_500L) return null
        val text = runCatching { readTailUtf8(livePhaseFile, 2048L) }.getOrNull()
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: return null
        return parseLivePhaseJson(text)
    }

    internal fun parseLivePhaseJson(json: String): DspLiveActivity? {
        val strings = HashMap<String, String>()
        JSON_STRING_FIELD.findAll(json).forEach { match ->
            strings[match.groupValues[1]] = match.groupValues[2]
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        val ints = HashMap<String, Int>()
        JSON_INT_FIELD.findAll(json).forEach { match ->
            match.groupValues[2].toIntOrNull()?.let { ints[match.groupValues[1]] = it }
        }
        val phase = strings["phase"]?.lowercase(Locale.US) ?: return null
        if (phase == "idle" || phase == "complete") return null
        val source = strings["source"]?.lowercase(Locale.US) ?: "native"
        val isAppEstimate = source == "app"
        val detail = strings["detail"]?.takeIf(String::isNotBlank)
        val promptTokens = ints["prompt_tokens"]?.takeIf { it > 0 }
        val prefillDone = ints["prefill_done"]?.takeIf { it >= 0 }
        val compiled = ints["compiled"]?.coerceAtLeast(0) ?: 0
        val cached = ints["cached"]?.coerceAtLeast(0) ?: 0
        val pass = ints["pass"]?.coerceAtLeast(0) ?: 0
        val totalPasses = ints["total_passes"]?.coerceAtLeast(0) ?: 0
        val emitted = ints["emitted_tokens"]?.coerceAtLeast(0) ?: 0

        return when (phase) {
            "model_load", "loading_model" -> DspLiveActivity(
                title = "Loading model weights & runtime…",
                detail = detail ?: "Opening canonical SDZ and initializing device buffers",
                stage = InferenceStageKind.MODEL_LOAD,
                isAppSideEstimate = isAppEstimate,
            )

            "render_prompt" -> {
                val tokText = promptTokens?.let { " ($it tokens)" } ?: ""
                DspLiveActivity(
                    title = "Preparing prompt$tokText…",
                    detail = detail ?: "Rendering chat template and tokenizing input",
                    stage = InferenceStageKind.PREFILL,
                    promptTokens = promptTokens,
                    isAppSideEstimate = isAppEstimate,
                )
            }

            "dsp_compile", "compile", "shader_compile" -> {
                val counts = buildList {
                    if (compiled > 0) add("$compiled compiled")
                    if (cached > 0) add("$cached cached")
                }.joinToString(", ")
                val suffix = if (counts.isNotEmpty()) " ($counts)" else ""
                DspLiveActivity(
                    title = "Compiling DSP / shaders$suffix…",
                    detail = detail ?: "Lowering MLIR kernels and building device pipelines",
                    stage = InferenceStageKind.DSP_COMPILE,
                    promptTokens = promptTokens,
                    compiledShaders = compiled,
                    cachedShaders = cached,
                    isAppSideEstimate = isAppEstimate,
                )
            }

            "plan_warmup", "warmup", "convergence" -> {
                val passText = if (pass > 0 && totalPasses > 0) " (pass $pass/$totalPasses)" else ""
                DspLiveActivity(
                    title = "Warming up decode plan$passText…",
                    detail = detail ?: "Freezing shapes and capturing accelerator replay graph",
                    stage = InferenceStageKind.PLAN_WARMUP,
                    promptTokens = promptTokens,
                    compiledShaders = compiled,
                    cachedShaders = cached,
                    isAppSideEstimate = isAppEstimate,
                )
            }

            "prefill" -> {
                val progressText = when {
                    prefillDone != null && prefillDone > 0 && promptTokens != null ->
                        " ($prefillDone/$promptTokens tokens)"
                    promptTokens != null -> " ($promptTokens tokens)"
                    else -> ""
                }
                DspLiveActivity(
                    title = "Prefill$progressText…",
                    detail = detail ?: "Evaluating prompt tokens before first output token",
                    stage = InferenceStageKind.PREFILL,
                    promptTokens = promptTokens,
                    prefillCompletedTokens = prefillDone,
                    compiledShaders = compiled,
                    cachedShaders = cached,
                    isAppSideEstimate = isAppEstimate,
                )
            }

            "decode", "native_decode", "decoding" -> {
                val tokText = if (emitted > 0) " ($emitted tokens)" else ""
                DspLiveActivity(
                    title = "Decoding response$tokText…",
                    detail = detail ?: "Generating tokens on accelerator",
                    stage = InferenceStageKind.DECODE,
                    promptTokens = promptTokens,
                    compiledShaders = compiled,
                    cachedShaders = cached,
                    emittedTokens = emitted,
                    isAppSideEstimate = isAppEstimate,
                )
            }

            else -> null
        }
    }

    internal fun parseDiagnosticsTail(
        diagnosticsFile: File,
        turnStartedAtMs: Long,
    ): DspLiveActivity? {
        if (!diagnosticsFile.isFile || diagnosticsFile.length() <= 0L) return null
        if (diagnosticsFile.lastModified() < turnStartedAtMs - 1_500L) return null
        val tail = runCatching { readTailUtf8(diagnosticsFile, TAIL_BYTES) }.getOrNull()
            ?.takeIf(String::isNotBlank)
            ?: return null
        return parseActivityFromText(tail)
    }

    internal fun parseActivityFromText(tail: String): DspLiveActivity? {
        val lines = tail.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.isEmpty()) return null
        val compiledCount = lines.count {
            it.contains("NNAPI_DEVICE_COMPILATION_COMMITTED") ||
                it.contains("NNAPI_PHASE compilation_finish_done") ||
                it.contains("VulkanPipelineCache: MLIR") ||
                it.contains("VulkanGraphBackend: seg[") ||
                (it.contains("platformPrecompileSegments: seg[") && it.contains("compiled by"))
        }
        val cachedCount = lines.count {
            it.contains("VulkanPipelineCache: cache HIT") ||
                it.contains("VulkanSpirvDiskCache: disk HIT") ||
                it.contains("NNAPI_PHASE compile_segment_hit")
        }
        for (index in lines.lastIndex downTo 0) {
            val line = lines[index]
            when {
                line.contains("SDX_PHASE_BEGIN phase=native_decode") ->
                    return DspLiveActivity(
                        title = "Decoding response…",
                        detail = "Running on-device accelerator plan",
                        stage = InferenceStageKind.DECODE,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )

                line.contains("SDX_PHASE_BEGIN phase=prefill") -> {
                    val tokens = PREFILL_TOKENS_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    val tokenText = if (tokens != null) " ($tokens tokens)" else ""
                    return DspLiveActivity(
                        title = "Processing prompt$tokenText…",
                        detail = "Running prefill pass before first token",
                        stage = InferenceStageKind.PREFILL,
                        promptTokens = tokens,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )
                }

                line.contains("VulkanPipelineCache: cache MISS") ||
                    line.contains("VulkanPipelineCache: MLIR") ||
                    line.contains("VulkanGraphBackend: seg[") -> {
                    val op = VULKAN_OP_REGEX.find(line)?.groupValues?.get(1)
                    val opText = if (op != null) " ($op)" else ""
                    val countText = if (compiledCount > 0) " · $compiledCount compiled" else ""
                    return DspLiveActivity(
                        title = "Compiling Vulkan shaders$opText…",
                        detail = "Lowering MLIR → SPIR-V & Vulkan pipelines$countText",
                        stage = InferenceStageKind.DSP_COMPILE,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )
                }

                line.contains("NNAPI_PHASE compilation_finish_begin") ||
                    line.contains("NNAPI_PHASE compilation_create_begin") ||
                    line.contains("NNAPI_PHASE model_build_begin") ||
                    line.contains("NNAPI_PHASE compile_admission_begin") -> {
                    val seg = SEGMENT_REGEX.find(line)?.groupValues?.get(1)
                    val segText = if (seg != null) " [$seg]" else ""
                    val progress = if (compiledCount > 0) " ($compiledCount compiled)" else ""
                    return DspLiveActivity(
                        title = "Compiling Edge TPU segment$segText…",
                        detail = "Building native NNAPI accelerator artifact$progress",
                        stage = InferenceStageKind.DSP_COMPILE,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )
                }

                line.contains("NNAPI_PHASE compile_segment_hit") -> {
                    val seg = SEGMENT_REGEX.find(line)?.groupValues?.get(1)
                    val segText = if (seg != null) " [$seg]" else ""
                    return DspLiveActivity(
                        title = "Restoring cached Edge TPU segment$segText…",
                        detail = "Reusing compiled accelerator artifact",
                        stage = InferenceStageKind.DSP_COMPILE,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )
                }

                line.contains("SDX_FIXED_PLAN_CONVERGENCE") -> {
                    val pass = CONVERGENCE_REGEX.find(line)?.groupValues?.get(1)
                    val passText = if (pass != null) " (pass $pass)" else ""
                    return DspLiveActivity(
                        title = "Warming up decode plan$passText…",
                        detail = "Stabilizing shapes and accelerator buffers",
                        stage = InferenceStageKind.PLAN_WARMUP,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )
                }

                line.contains("platformPrecompileSegments") ||
                    line.contains("VULKAN_SHADER") ||
                    line.contains("SPIR-V") ->
                    return DspLiveActivity(
                        title = "Compiling accelerator kernels…",
                        detail = "Building device shaders and graph segments",
                        stage = InferenceStageKind.DSP_COMPILE,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )

                line.contains("NNAPI_PHASE start_compute_begin") ||
                    line.contains("NNAPI_PHASE event_wait_begin") ->
                    return DspLiveActivity(
                        title = "Running Edge TPU execution…",
                        detail = "Computing neural layers on accelerator",
                        stage = InferenceStageKind.PREFILL,
                        compiledShaders = compiledCount,
                        cachedShaders = cachedCount,
                    )
            }
        }
        return null
    }

    /**
     * Checks cache directory mtimes first (O(1) when warm) and only counts freshly written
     * shader/pipeline artifacts when a cache directory actually changed during this turn.
     */
    private fun inspectRecentCacheActivity(
        root: File,
        turnStartedAtMs: Long,
        activeWindowSinceMs: Long,
        promptTokens: Int?,
    ): DspLiveActivity? {
        if (!root.exists()) return null
        val stats = CacheWriteStats()
        scanModifiedCacheDirs(root, turnStartedAtMs, activeWindowSinceMs, 0, stats)
        if (!stats.hasActiveWrite) return null
        val count = stats.freshArtifacts
        val countLabel = if (count > 0) " ($count artifacts)" else ""
        return DspLiveActivity(
            title = if (count > 0) "Compiling accelerator plan$countLabel…" else "Compiling accelerator plan…",
            detail = "Writing device shader & pipeline cache (reused on future turns)",
            stage = InferenceStageKind.DSP_COMPILE,
            promptTokens = promptTokens,
            compiledShaders = count,
        )
    }

    private class CacheWriteStats {
        var hasActiveWrite: Boolean = false
        var freshArtifacts: Int = 0
    }

    private fun scanModifiedCacheDirs(
        dir: File,
        turnStartedAtMs: Long,
        activeWindowSinceMs: Long,
        depth: Int,
        stats: CacheWriteStats,
    ) {
        if (depth > 3 || !dir.exists()) return
        if (dir.isFile) {
            val mtime = dir.lastModified()
            if (mtime >= activeWindowSinceMs) stats.hasActiveWrite = true
            if (mtime >= turnStartedAtMs && isShaderOrPipelineArtifact(dir.name)) {
                stats.freshArtifacts++
            }
            return
        }
        val children = dir.listFiles() ?: return
        val dirModifiedRecently = dir.lastModified() >= turnStartedAtMs - 1_000L
        for (child in children) {
            if (child.isDirectory) {
                scanModifiedCacheDirs(child, turnStartedAtMs, activeWindowSinceMs, depth + 1, stats)
            } else if (dirModifiedRecently) {
                val mtime = child.lastModified()
                if (mtime >= activeWindowSinceMs) {
                    stats.hasActiveWrite = true
                }
                if (mtime >= turnStartedAtMs && isShaderOrPipelineArtifact(child.name)) {
                    stats.freshArtifacts++
                }
            }
        }
    }

    private fun isShaderOrPipelineArtifact(name: String): Boolean =
        name.endsWith(".spv") || name.endsWith(".vkpc") || name.endsWith(".bin")

    private fun readTailUtf8(file: File, maxBytes: Long): String {
        FileInputStream(file).use { input ->
            val channel = input.channel
            val size = channel.size()
            val start = (size - maxBytes).coerceAtLeast(0L)
            channel.position(start)
            val remaining = (size - start).toInt().coerceAtLeast(0)
            val buffer = ByteArray(remaining)
            var offset = 0
            while (offset < remaining) {
                val read = input.read(buffer, offset, remaining - offset)
                if (read <= 0) break
                offset += read
            }
            return String(buffer, 0, offset, StandardCharsets.UTF_8)
        }
    }
}

/**
 * Reads live memory footprint for the app's `:sdx_model_runtime` process (falling back to the
 * current process). Android 14+ omits Vulkan `GL mtrack` from unprivileged
 * `ActivityManager.getProcessMemoryInfo()`, whereas same-UID `/proc/<pid>/status` `VmRSS`
 * captures the full mapped RSS including Vulkan UMA allocations.
 */
internal object RuntimeMemoryReader {
    private val PROC_KB_REGEX = Regex("""^(VmRSS|VmSwap):\s+(\d+)\s+kB""")

    fun sampleSummary(context: Context): String? = runCatching {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return@runCatching null
        val targetPid = am.runningAppProcesses
            ?.firstOrNull { it.processName.endsWith(":sdx_model_runtime") }
            ?.pid
            ?: Process.myPid()

        val (procRssKb, procSwapKb) = readProcStatusKb(targetPid)
        val info = runCatching { am.getProcessMemoryInfo(intArrayOf(targetPid)).firstOrNull() }.getOrNull()
        val pssKb = info?.totalPss?.coerceAtLeast(0) ?: 0
        val stats = runCatching { info?.memoryStats }.getOrNull().orEmpty()
        val graphicsKb = stats["summary.graphics"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val infoSwapKb = stats["summary.total-swap"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        val totalKb = maxOf(procRssKb, pssKb)
        val swapKb = maxOf(procSwapKb, infoSwapKb)
        if (totalKb <= 0) return@runCatching null
        formatMemorySummary(totalKb, graphicsKb, swapKb)
    }.getOrNull()

    internal fun parseProcStatusKb(text: String): Pair<Int, Int> {
        var rssKb = 0
        var swapKb = 0
        for (rawLine in text.lineSequence()) {
            val match = PROC_KB_REGEX.find(rawLine.trim()) ?: continue
            val kb = match.groupValues[2].toIntOrNull()?.coerceAtLeast(0) ?: continue
            when (match.groupValues[1]) {
                "VmRSS" -> rssKb = kb
                "VmSwap" -> swapKb = kb
            }
        }
        return rssKb to swapKb
    }

    private fun readProcStatusKb(pid: Int): Pair<Int, Int> = runCatching {
        val statusFile = File("/proc/$pid/status")
        if (!statusFile.isFile || !statusFile.canRead()) return@runCatching 0 to 0
        parseProcStatusKb(statusFile.readText(StandardCharsets.UTF_8))
    }.getOrDefault(0 to 0)

    internal fun formatMemorySummary(totalPssKb: Int, graphicsKb: Int, swapKb: Int): String {
        val parts = ArrayList<String>(3)
        if (graphicsKb >= 16 * 1024) {
            parts.add("GPU ${formatKb(graphicsKb)}")
        }
        if (swapKb >= 16 * 1024) {
            parts.add("Swap ${formatKb(swapKb)}")
        }
        val base = "Mem ${formatKb(totalPssKb)}"
        return if (parts.isEmpty()) base else "$base (${parts.joinToString(" · ")})"
    }

    private fun formatKb(kb: Int): String {
        val mb = kb / 1024.0
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.0f MB", mb)
        }
    }
}
