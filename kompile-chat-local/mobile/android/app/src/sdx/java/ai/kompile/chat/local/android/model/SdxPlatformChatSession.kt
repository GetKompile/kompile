package ai.kompile.chat.local.android.model

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import ai.kompile.chat.local.ChatException
import ai.kompile.chat.local.GenOptions
import ai.kompile.chat.local.android.BuildConfig
import ai.kompile.chat.local.android.acquisition.HuggingFaceGgmlAcquisition
import ai.kompile.chat.local.android.diagnostics.DspDiagnosticsTraceLog
import ai.kompile.chat.local.android.diagnostics.DspLivePhaseFile
import ai.kompile.chat.local.android.diagnostics.NativeOperationCheckpoint
import ai.kompile.chat.local.android.diagnostics.NativeOperationTransaction
import ai.kompile.chat.local.android.diagnostics.SmokeDecodeTraceLog
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/** Provider-owned SDX session. No native object from this contract may cross Binder. */
internal interface SdxOwnedPlatformChatSession {
    val routeName: String
    val modelId: String

    fun generate(
        requestJson: String,
        opts: GenOptions,
        onChunk: Consumer<String>?,
        operation: NativeOperationTransaction
    ): String

    fun cancel(operation: NativeOperationTransaction)

    fun close(operation: NativeOperationTransaction)
}

private const val TRACE_UTF8_HEX_PREFIX_BYTES = 256
private const val TRACE_TEXT_PREVIEW_CHARS = 512

private fun utf8Sha256(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(
        value.toByteArray(StandardCharsets.UTF_8)
    )
    val hex = StringBuilder(digest.size * 2)
    digest.forEach { byte ->
        val unsigned = byte.toInt() and 0xff
        hex.append("0123456789abcdef"[unsigned ushr 4])
        hex.append("0123456789abcdef"[unsigned and 0x0f])
    }
    return hex.toString()
}

private fun utf8HexPrefix(value: String, maxBytes: Int = TRACE_UTF8_HEX_PREFIX_BYTES): String {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    val count = bytes.size.coerceAtMost(maxBytes)
    val hex = StringBuilder(count * 2)
    for (index in 0 until count) {
        val unsigned = bytes[index].toInt() and 0xff
        hex.append("0123456789abcdef"[unsigned ushr 4])
        hex.append("0123456789abcdef"[unsigned and 0x0f])
    }
    return hex.toString()
}

/**
 * Owns one shared sdx_llm ABI runtime inside the app-private runtime process.
 *
 * Android supplies process isolation, journaling, and notifications. Canonical SDZ resolution,
 * target policy, tokenizer ownership, chat-template rendering, and token generation all remain in
 * the same Java/Graal implementation used by the desktop and iOS bindings.
 */
internal object SdxPlatformRuntimeOwner {

    private const val STATUS_OK = 0
    private const val RESOLVED_MODEL_SCHEMA = "sdx-resolved-text-model-v1"

    fun open(
        context: Context,
        modelPath: String,
        diagnosticModelPath: String = modelPath,
        diagnosticMode: ModelDiagnosticMode = ModelDiagnosticMode.OFF,
        expectedCompileKey: String? = null,
        routeName: String,
        modelIdPrefix: String,
        loadTransaction: NativeOperationTransaction
    ): SdxOwnedPlatformChatSession {
        val applicationContext = context.applicationContext
        val effectiveDiagnosticMode = effectiveDiagnosticModeForRuntime(diagnosticMode)
        val trace = SmokeDecodeTraceLog(
            applicationContext,
            enabled = effectiveDiagnosticMode.capturesSmokeTrace,
        )
        trace.record(
            "runtime_diagnostics_configured",
            loadTransaction.snapshot().attemptId,
            mapOf(
                "requested_diagnostic_mode" to diagnosticMode.wireValue,
                "diagnostic_mode" to effectiveDiagnosticMode.wireValue,
                "dsp_categories" to effectiveDiagnosticMode.dspCategories,
                "dsp_level" to effectiveDiagnosticMode.dspLevel,
                "native_op_sanity" to effectiveDiagnosticMode.nativeOpSanity,
                "dsp_trace_location" to if (effectiveDiagnosticMode.capturesDspTrace) {
                    DspDiagnosticsTraceLog(applicationContext).locationDescription()
                } else {
                    "disabled"
                },
            )
        )
        check(Application.getProcessName() == sdxRuntimeProcessName(applicationContext.packageName)) {
            "Direct SDX runtime initialization is allowed only in the app-private runtime process."
        }

        var native: SdxAndroidLlmAbi? = null
        var runtime: SdxNativeHandle? = null
        var model: SdxNativeHandle? = null
        try {
            val source = File(modelPath).canonicalFile
            val isRawGguf = source.extension.equals("gguf", ignoreCase = true) ||
                source.extension.equals("ggml", ignoreCase = true)
            require(source.isFile && source.canRead()) {
                if (isRawGguf) {
                    "GGUF model is not readable: ${source.absolutePath}"
                } else {
                    "Canonical SDZ model is not readable: ${source.absolutePath}"
                }
            }
            require(source.extension.equals("sdz", ignoreCase = true) || isRawGguf) {
                "Local SDX models use the canonical sharded .sdz format or opt-in Flash MoE direct .gguf/.ggml"
            }

            checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.PREPARE_DEVICE_CACHE)
            val modelCache = SdxStorageLayout.modelCacheRoot(applicationContext)
            require(modelCache.isDirectory || modelCache.mkdirs()) {
                "Unable to create the app-owned SDX model cache: ${modelCache.absolutePath}"
            }
            val deviceCache = SdxStorageLayout.dspCacheRoot(applicationContext)
            require(deviceCache.isDirectory || deviceCache.mkdirs()) {
                "Unable to create the DSP disk cache: ${deviceCache.absolutePath}"
            }
            val kvPrefixCache = SdxStorageLayout.kvPrefixCacheRoot(applicationContext)
            require(kvPrefixCache.isDirectory || kvPrefixCache.mkdirs()) {
                "Unable to create the KV prefix disk cache: ${kvPrefixCache.absolutePath}"
            }

            val library = SdxAndroidLlmLibrary.configure(applicationContext, effectiveDiagnosticMode)
            checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.LOAD_NATIVE_TRANSPORT)
            val abi = SdxAndroidLlmLibrary.bind(library)
            native = abi

            checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.CREATE_NATIVE_RUNTIME)
            val runtimeHandle = abi.sdxLlmCreateRuntime()
                ?: throw ChatException("SDX failed to create its shared compiled-model runtime")
            runtime = runtimeHandle

            checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.QUERY_RUNTIME_ABI)
            val runtimeAbi = abi.sdxLlmAbiVersion(runtimeHandle)
            check(runtimeAbi == SdxAndroidLlmAbi.ABI_VERSION) {
                "libsdx_llm ABI mismatch: app=${SdxAndroidLlmAbi.ABI_VERSION} library=$runtimeAbi"
            }

            if (isRawGguf) {
                checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.RESOLVE_MODEL_ASSETS)
                val companionTokenizer = HuggingFaceGgmlAcquisition
                    .existingTokenizerJsonPath(source.toPath())
                    ?.toFile()
                    ?.absolutePath
                val activityManager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                activityManager?.getMemoryInfo(memInfo)
                val availMemBytes = if (memInfo.availMem > 0L) memInfo.availMem else 1024L * 1024L * 1024L
                val deviceCacheBytes = ((availMemBytes * 40L) / 100L)
                    .coerceIn(256L * 1024L * 1024L, 2L * 1024L * 1024L * 1024L)
                val histogramPath = File(deviceCache, "${source.name}.moe-hist.bin").absolutePath
                val moeOptions = JSONObject()
                    .put("enabled", true)
                    .put("tierMode", "UNIFIED_2TIER")
                    .put("deviceCacheBytes", deviceCacheBytes)
                    .put("hostCacheBytes", 0L)
                    .put("useIoUring", false)
                    .put("useODirect", true)
                    .put("apstKeepAlive", false)
                    .put("autoHistogram", true)
                    .put("histogramPath", histogramPath)
                    .put("widePrefillEnabled", true)
                    .put("widePrefillMaxChunkSize", 2048)
                val loadOptionsJson = JSONObject()
                    .put("ssdExpertOffload", moeOptions)
                    .put("prefixCacheDiskEnabled", true)
                    .put("prefixCacheDiskDir", kvPrefixCache.absolutePath)
                    .put("prefixCacheDiskMaxBytes", 512L * 1024L * 1024L)
                    .put("prefixCacheDiskMinTokens", 64)
                    .put(
                        "prefixCacheModelFingerprint",
                        "target=FLASH_MOE_GGUF|file=${source.absolutePath}|len=${source.length()}"
                    )
                    .toString()

                val effectiveRoute = "$routeName/FLASH_MOE_GGUF"
                val livePhaseFile = DspLivePhaseFile.prepare(applicationContext)
                DspLivePhaseFile.writeStage(
                    target = livePhaseFile,
                    phase = "model_load",
                    detail = "Loading ${source.name} via Flash MoE direct GGUF",
                    source = "app",
                )
                checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.LOAD_MODEL_BUNDLE)
                val loadHeartbeat = trace.startHeartbeat(
                    loadTransaction.snapshot().attemptId,
                    "sdxLlmLoadModel"
                )
                val modelHandle = try {
                    abi.sdxLlmLoadModel(
                        runtimeHandle,
                        source.absolutePath,
                        companionTokenizer,
                        loadOptionsJson
                    )
                } finally {
                    loadHeartbeat.close()
                    DspLivePhaseFile.writeStage(livePhaseFile, phase = "idle", source = "app")
                } ?: throw ChatException(
                    "SDX could not load direct Flash MoE GGUF ${source.name}: " +
                        lastError(abi, runtimeHandle)
                )
                model = modelHandle

                val session = Session(
                    native = abi,
                    runtime = runtimeHandle,
                    model = modelHandle,
                    routeName = effectiveRoute,
                    modelId = "$modelIdPrefix:${source.name}",
                    trace = trace,
                    livePhaseFile = livePhaseFile,
                )
                loadTransaction.complete()
                return session
            }

            checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.RESOLVE_MODEL_ASSETS)
            val resolvedRef = SdxPointerByReference()
            val resolveHeartbeat = trace.startHeartbeat(
                loadTransaction.snapshot().attemptId,
                "sdxLlmResolveModelBundle"
            )
            val resolveStatus = try {
                abi.sdxLlmResolveModelBundle(
                    runtimeHandle,
                    source.absolutePath,
                    BuildConfig.SDX_TARGET_PROFILE,
                    modelCache.absolutePath,
                    resolvedRef
                )
            } finally {
                resolveHeartbeat.close()
            }
            requireStatus(
                abi,
                runtimeHandle,
                resolveStatus,
                "SDX could not resolve ${source.name} for ${BuildConfig.SDX_TARGET_PROFILE}"
            )
            val resolved = JSONObject(
                readAndFree(abi, runtimeHandle, resolvedRef.value, "resolved model")
            )
            check(resolved.optString("schema") == RESOLVED_MODEL_SCHEMA) {
                "Unsupported resolved SDX model schema: ${resolved.optString("schema")}"
            }
            check(resolved.getString("targetProfile") == BuildConfig.SDX_TARGET_PROFILE) {
                "Resolved SDX target ${resolved.getString("targetProfile")} does not match " +
                    BuildConfig.SDX_TARGET_PROFILE
            }
            expectedCompileKey?.let { expected ->
                val actual = resolved.getString("compileKey")
                check(actual == expected) {
                    "Resolved SDX compile key $actual does not match selected cache entry $expected"
                }
            }
            val bundle = requireCachePath(
                modelCache,
                File(resolved.getString("modelPath")),
                "runtime model",
                allowDirectory = true
            )
            val tokenizer = requireCachePath(
                modelCache,
                File(resolved.getString("tokenizerPath")),
                "tokenizer",
                allowDirectory = false
            )

            val livePhaseFile = DspLivePhaseFile.prepare(applicationContext)
            DspLivePhaseFile.writeStage(
                target = livePhaseFile,
                phase = "model_load",
                detail = "Loading ${source.name} on $routeName",
                source = "app",
            )
            checkpointLoad(trace, loadTransaction, NativeOperationCheckpoint.LOAD_MODEL_BUNDLE)
            val loadHeartbeat = trace.startHeartbeat(
                loadTransaction.snapshot().attemptId,
                "sdxLlmLoadCompiledModel"
            )
            val modelHandle = try {
                val compileKey = resolved.optString("compileKey", "")
                val modelFingerprint =
                    "target=${BuildConfig.SDX_TARGET_PROFILE}|compileKey=$compileKey|bundle=${bundle.absolutePath}"
                abi.sdxLlmLoadCompiledModel(
                    runtimeHandle,
                    bundle.absolutePath,
                    tokenizer.absolutePath,
                    BuildConfig.SDX_TARGET_PROFILE,
                    JSONObject()
                        .put("deviceCompilationCacheDirectory", deviceCache.absolutePath)
                        .put("prefixCacheDiskEnabled", true)
                        .put("prefixCacheDiskDir", kvPrefixCache.absolutePath)
                        .put("prefixCacheDiskMaxBytes", 512L * 1024L * 1024L)
                        .put("prefixCacheDiskMinTokens", 64)
                        .put("prefixCacheModelFingerprint", modelFingerprint)
                        .toString()
                )
            } finally {
                loadHeartbeat.close()
                DspLivePhaseFile.writeStage(livePhaseFile, phase = "idle", source = "app")
            } ?: throw ChatException(
                "SDX could not load the canonical compiled bundle: " +
                    lastError(abi, runtimeHandle)
            )
            model = modelHandle

            val session = Session(
                native = abi,
                runtime = runtimeHandle,
                model = modelHandle,
                routeName = routeName,
                modelId = "$modelIdPrefix:${source.name}",
                trace = trace,
                livePhaseFile = livePhaseFile,
            )
            loadTransaction.complete()
            return session
        } catch (failure: Throwable) {
            val failedCheckpoint = loadTransaction.snapshot().checkpoint
            val abi = native
            val runtimeHandle = runtime
            val modelHandle = model
            if (abi != null && runtimeHandle != null && modelHandle != null) {
                closeAndSuppress(
                    loadTransaction,
                    NativeOperationCheckpoint.CLOSE_MODEL,
                    failure
                ) {
                    requireStatus(
                        abi,
                        runtimeHandle,
                        abi.sdxLlmUnloadModel(runtimeHandle, modelHandle),
                        "SDX compiled-model cleanup failed"
                    )
                }
            }
            if (abi != null && runtimeHandle != null) {
                closeAndSuppress(
                    loadTransaction,
                    NativeOperationCheckpoint.CLOSE_RUNTIME,
                    failure
                ) {
                    val status = abi.sdxLlmDestroyRuntime(runtimeHandle)
                    check(status == STATUS_OK) {
                        "SDX runtime cleanup failed (status=$status)"
                    }
                }
            }
            try {
                loadTransaction.checkpoint(failedCheckpoint)
            } catch (journalFailure: Throwable) {
                failure.addSuppressed(journalFailure)
            }
            throw failure
        }
    }

    private fun checkpointLoad(
        trace: SmokeDecodeTraceLog,
        transaction: NativeOperationTransaction,
        checkpoint: NativeOperationCheckpoint
    ) {
        transaction.checkpoint(checkpoint)
        trace.record(
            "runtime_load_checkpoint",
            transaction.snapshot().attemptId,
            mapOf(
                "checkpoint" to checkpoint.name,
                "pid" to android.os.Process.myPid()
            )
        )
    }

    private inline fun closeAndSuppress(
        transaction: NativeOperationTransaction,
        checkpoint: NativeOperationCheckpoint,
        primary: Throwable,
        close: () -> Unit
    ) {
        try {
            transaction.checkpoint(checkpoint)
        } catch (checkpointFailure: Throwable) {
            primary.addSuppressed(checkpointFailure)
        }
        try {
            close()
        } catch (closeFailure: Throwable) {
            primary.addSuppressed(closeFailure)
        }
    }

    private fun requireCachePath(
        cacheRoot: File,
        candidate: File,
        description: String,
        allowDirectory: Boolean
    ): File {
        val root = cacheRoot.canonicalFile
        val value = candidate.canonicalFile
        val rootPath = root.absolutePath
        val valuePath = value.absolutePath
        require(valuePath == rootPath || valuePath.startsWith(rootPath + File.separator)) {
            "Resolved $description escaped the app-owned SDX cache: $valuePath"
        }
        require(if (allowDirectory) value.isDirectory else value.isFile && value.canRead()) {
            "Resolved $description is not readable: $valuePath"
        }
        return value
    }

    private fun readAndFree(
        native: SdxAndroidLlmAbi,
        runtime: SdxNativeHandle,
        pointer: SdxNativeHandle?,
        description: String
    ): String {
        val value = pointer
            ?: throw ChatException("SDX returned a null $description pointer")
        return try {
            native.sdxLlmReadUtf8(value)
        } finally {
            native.sdxLlmFree(runtime, value)
        }
    }

    private fun lastError(native: SdxAndroidLlmAbi, runtime: SdxNativeHandle): String =
        readCompleteSdxLastError { buffer ->
            native.sdxLlmGetLastError(runtime, buffer, buffer.size)
        }

    private fun requireStatus(
        native: SdxAndroidLlmAbi,
        runtime: SdxNativeHandle,
        status: Int,
        action: String
    ) {
        if (status != STATUS_OK) {
            throw ChatException("$action (status=$status): ${lastError(native, runtime)}")
        }
    }

    private class Session(
        private val native: SdxAndroidLlmAbi,
        private val runtime: SdxNativeHandle,
        private val model: SdxNativeHandle,
        override val routeName: String,
        override val modelId: String,
        private val trace: SmokeDecodeTraceLog,
        private val livePhaseFile: File,
    ) : SdxOwnedPlatformChatSession {
        private val cancelRequested = AtomicBoolean(false)

        override fun generate(
            requestJson: String,
            opts: GenOptions,
            onChunk: Consumer<String>?,
            operation: NativeOperationTransaction
        ): String {
            cancelRequested.set(false)
            val attemptId = operation.snapshot().attemptId
            val canonicalRequestJson = JSONObject(requestJson).toString()

            DspLivePhaseFile.writeStage(
                target = livePhaseFile,
                phase = "render_prompt",
                detail = "Rendering chat template",
                source = "app",
            )
            operation.checkpoint(NativeOperationCheckpoint.RENDER_CHAT_TEMPLATE)
            trace.record(
                "render_prompt_enter",
                attemptId,
                mapOf("route" to routeName, "process" to Application.getProcessName())
            )
            val promptRef = SdxPointerByReference()
            val renderStatus = native.sdxLlmRenderChatPrompt(
                runtime,
                model,
                canonicalRequestJson,
                1,
                promptRef
            )
            requireStatus(
                native,
                runtime,
                renderStatus,
                "SDX could not render the model chat template"
            )
            val prompt = readAndFree(native, runtime, promptRef.value, "rendered prompt")

            operation.checkpoint(NativeOperationCheckpoint.GENERATE_TOKENS)
            val tokenCount = native.sdxLlmTokenCount(runtime, model, prompt)
            requireStatus(
                native,
                runtime,
                tokenCount.status,
                "SDX could not count rendered prompt tokens"
            )
            DspLivePhaseFile.writeStage(
                target = livePhaseFile,
                phase = "prefill",
                detail = "Evaluating prompt tokens into KV cache on $routeName",
                source = "app",
                promptTokens = tokenCount.count,
                maxTokens = opts.maxTokens(),
            )
            trace.record(
                "render_prompt_return",
                attemptId,
                mapOf(
                    "prompt_chars" to prompt.length,
                    "prompt_utf8_bytes" to prompt.toByteArray(StandardCharsets.UTF_8).size,
                    "prompt_utf8_sha256" to utf8Sha256(prompt),
                    "prompt_utf8_hex_prefix" to utf8HexPrefix(prompt),
                    "prompt_tokens" to tokenCount.count,
                    "context_policy" to "native_fixed_plan_rolling_window"
                )
            )

            val callbackFailure = AtomicReference<Throwable?>()
            val chunkCount = AtomicInteger(0)
            val chunkChars = AtomicLong(0L)
            val chunkCallback = if (onChunk == null) null else
                SdxAndroidLlmAbi.ChunkCallback { chunk ->
                    try {
                        val text = chunk.orEmpty()
                        if (text.isNotEmpty()) {
                            val count = chunkCount.incrementAndGet()
                            val chars = chunkChars.addAndGet(text.length.toLong())
                            if (count == 1 || count % 8 == 0) {
                                DspLivePhaseFile.writeStage(
                                    target = livePhaseFile,
                                    phase = "decode",
                                    detail = "Streaming tokens on $routeName",
                                    source = "app",
                                    promptTokens = tokenCount.count,
                                    emittedTokens = count,
                                    maxTokens = opts.maxTokens(),
                                )
                            }
                            onChunk?.accept(text)
                            if (count == 1 || count % 16 == 0) {
                                val chunkFields = mutableMapOf<String, Any?>(
                                    "chunk_count" to count,
                                    "chunk_chars" to chars,
                                    "chunk_utf8_bytes" to
                                        text.toByteArray(StandardCharsets.UTF_8).size
                                )
                                if (count == 1) {
                                    chunkFields["chunk_text"] = text
                                    chunkFields["chunk_utf8_sha256"] = utf8Sha256(text)
                                    chunkFields["chunk_utf8_hex_prefix"] = utf8HexPrefix(text)
                                }
                                trace.record("native_chunk", attemptId, chunkFields)
                            }
                        }
                    } catch (failure: Throwable) {
                        callbackFailure.compareAndSet(null, failure)
                        cancelRequested.set(true)
                    }
                }
            val cancelCallback = SdxAndroidLlmAbi.CancelCallback {
                if (cancelRequested.get() || callbackFailure.get() != null) 1 else 0
            }
            val outputRef = SdxPointerByReference()
            trace.record(
                "native_generate_enter",
                attemptId,
                mapOf(
                    "max_tokens" to opts.maxTokens(),
                    "pid" to android.os.Process.myPid(),
                    "prompt_utf8_bytes" to prompt.toByteArray(StandardCharsets.UTF_8).size,
                    "prompt_utf8_sha256" to utf8Sha256(prompt),
                    "options_json" to opts.toOptionsJson()
                )
            )
            val heartbeat = trace.startHeartbeat(attemptId, "sdxLlmGenerateStreaming")
            val generationStatus: Int
            try {
                generationStatus = native.sdxLlmGenerateStreaming(
                    runtime,
                    model,
                    prompt,
                    JSONObject(opts.toOptionsJson())
                        .put("promptMode", "rendered_chat")
                        .toString(),
                    chunkCallback,
                    cancelCallback,
                    outputRef
                )
            } catch (failure: Throwable) {
                trace.recordFailure("native_generate_failed", attemptId, failure)
                throw failure
            } finally {
                heartbeat.close()
                DspLivePhaseFile.writeStage(livePhaseFile, phase = "idle", source = "app")
            }
            trace.record(
                "native_generate_return",
                attemptId,
                mapOf(
                    "status" to generationStatus,
                    "chunk_count" to chunkCount.get(),
                    "chunk_chars" to chunkChars.get()
                )
            )
            callbackFailure.get()?.let {
                trace.recordFailure("native_callback_failed", attemptId, it)
                throw it
            }
            requireStatus(
                native,
                runtime,
                generationStatus,
                "SDX compiled-model generation failed"
            )
            val generationReportRef = SdxPointerByReference()
            val generationReportStatus = native.sdxLlmLastResultJson(
                runtime,
                model,
                generationReportRef
            )
            var generationReport: JSONObject? = null
            if (generationReportStatus == STATUS_OK && generationReportRef.value != null) {
                val report = JSONObject(
                    readAndFree(
                        native,
                        runtime,
                        generationReportRef.value,
                        "native generation report"
                    )
                )
                generationReport = report
                val prefillNs = report.optLong("prefillTimeNanos", -1L)
                val decodeNs = report.optLong("decodeTimeNanos", -1L)
                val prefixCacheLoadNs = report.optLong("prefixCacheLoadTimeNanos", 0L)
                trace.recordSummary(
                    "native_generation_metrics",
                    attemptId,
                    mapOf(
                        "route" to routeName,
                        "prompt_tokens" to report.optInt("promptTokens", -1),
                        "generated_tokens" to report.optInt("generatedTokens", -1),
                        "prefix_cache_hit_tokens" to report.optInt("prefixCacheHitTokens", 0),
                        "prefix_cache_hit_tier" to report.optInt("prefixCacheHitTier", 0),
                        "prefix_cache_load_ms" to (if (prefixCacheLoadNs > 0L) prefixCacheLoadNs / 1_000_000L else 0L),
                        "prefill_ms" to (if (prefillNs >= 0L) prefillNs / 1_000_000L else -1L),
                        "decode_ms" to (if (decodeNs >= 0L) decodeNs / 1_000_000L else -1L),
                        "decode_tokens_per_second" to
                            report.optDouble("decodeTokensPerSecond", -1.0),
                        "plan_phase" to report.optInt("planPhase", -1),
                        "execution_count" to report.optInt("executionCount", -1),
                        "used_fallback" to report.optInt("usedFallback", -1),
                        "finish_reason" to report.optString("finishReason", "")
                    )
                )
                trace.record(
                    "native_generation_report",
                    attemptId,
                    mapOf(
                        "prompt_tokens" to report.optInt("promptTokens", -1),
                        "generated_tokens" to report.optInt("generatedTokens", -1),
                        "prefill_ns" to prefillNs,
                        "decode_ns" to decodeNs,
                        "decode_tokens_per_second" to
                            report.optDouble("decodeTokensPerSecond", -1.0),
                        "plan_phase" to report.optInt("planPhase", -1),
                        "execution_count" to report.optInt("executionCount", -1),
                        "used_fallback" to report.optInt("usedFallback", -1),
                        "prompt_token_ids" to
                            (report.optJSONArray("promptTokenIds")?.toString() ?: "[]"),
                        "generated_token_ids" to
                            (report.optJSONArray("generatedTokenIds")?.toString() ?: "[]"),
                        "report_json" to report.toString()
                    )
                )
            } else {
                generationReportRef.value?.let { native.sdxLlmFree(runtime, it) }
                trace.record(
                    "native_generation_report_unavailable",
                    attemptId,
                    mapOf("status" to generationReportStatus)
                )
            }
            val rawDecoded = readAndFree(
                native, runtime, outputRef.value, "generated text"
            )
            val parsedRef = SdxPointerByReference()
            val parseStatus = native.sdxLlmParseChatResult(
                runtime,
                model,
                canonicalRequestJson,
                rawDecoded,
                parsedRef
            )
            requireStatus(
                native,
                runtime,
                parseStatus,
                "SDX could not decode the model-owned chat result"
            )
            val structured = JSONObject(
                readAndFree(native, runtime, parsedRef.value, "structured chat result")
            )
            val decoded = structured.optString("content").trim()
            val toolCallCount = structured.getJSONArray("toolCalls").length()
            val protocolErrorCount = structured.getJSONArray("protocolErrors").length()
            trace.record(
                "native_output_ready",
                attemptId,
                mapOf(
                    "output_chars" to decoded.length,
                    "output_utf8_bytes" to decoded.toByteArray(StandardCharsets.UTF_8).size,
                    "output_utf8_sha256" to utf8Sha256(decoded),
                    "output_utf8_hex_prefix" to utf8HexPrefix(decoded),
                    "output_preview" to decoded.take(TRACE_TEXT_PREVIEW_CHARS),
                    "raw_decoded_chars" to rawDecoded.length,
                    "raw_decoded_utf8_bytes" to rawDecoded.toByteArray(StandardCharsets.UTF_8).size,
                    "raw_decoded_utf8_sha256" to utf8Sha256(rawDecoded),
                    "raw_decoded_utf8_hex_prefix" to utf8HexPrefix(rawDecoded),
                    "tool_calls" to toolCallCount,
                    "protocol_errors" to protocolErrorCount,
                    "chunk_count" to chunkCount.get(),
                    "chunk_chars" to chunkChars.get()
                )
            )
            if (decoded.isEmpty() && toolCallCount == 0 && protocolErrorCount == 0) {
                val report = generationReport
                val finishReason = report?.optString("finishReason")
                    ?.takeIf { it.isNotBlank() } ?: "unavailable"
                val generatedTokens = report?.optInt("generatedTokens", -1) ?: -1
                val generatedTokenIds =
                    report?.optJSONArray("generatedTokenIds")?.toString() ?: "[]"
                val generatedTokenIdsForError =
                    if (generatedTokenIds.length <= TRACE_TEXT_PREVIEW_CHARS) {
                        generatedTokenIds
                    } else {
                        generatedTokenIds.take(TRACE_TEXT_PREVIEW_CHARS) + "..."
                    }
                trace.record(
                    "native_empty_output",
                    attemptId,
                    mapOf(
                        "finish_reason" to finishReason,
                        "generated_tokens" to generatedTokens,
                        "generated_token_ids" to generatedTokenIds,
                        "raw_decoded_chars" to rawDecoded.length,
                        "raw_decoded_utf8_hex_prefix" to utf8HexPrefix(rawDecoded),
                        "chunk_count" to chunkCount.get(),
                        "chunk_chars" to chunkChars.get()
                    )
                )
                throw ChatException(
                    "SDX returned no assistant text after compiled generation: " +
                        "finish_reason=$finishReason, " +
                        "generated_tokens=$generatedTokens, " +
                        "generated_token_ids_preview=$generatedTokenIdsForError, " +
                        "raw_decoded_chars=${rawDecoded.length}, " +
                        "raw_decoded_utf8_hex_prefix=${utf8HexPrefix(rawDecoded)}, " +
                        "chunk_count=${chunkCount.get()}"
                )
            }
            operation.complete()
            return structured.toString()
        }

        override fun cancel(operation: NativeOperationTransaction) {
            operation.checkpoint(NativeOperationCheckpoint.CANCEL_GENERATION)
            // The Graal isolate handle is thread-bound. Cancellation is observed by the callback
            // on the owning generation thread; no C ABI call crosses threads.
            cancelRequested.set(true)
            operation.complete()
        }

        override fun close(operation: NativeOperationTransaction) {
            var firstFailure: Throwable? = null
            var firstFailureCheckpoint: NativeOperationCheckpoint? = null
            val closeSteps = listOf<Pair<NativeOperationCheckpoint, () -> Unit>>(
                NativeOperationCheckpoint.CLOSE_MODEL to {
                    requireStatus(
                        native,
                        runtime,
                        native.sdxLlmUnloadModel(runtime, model),
                        "SDX compiled-model unload failed"
                    )
                },
                NativeOperationCheckpoint.CLOSE_RUNTIME to {
                    val status = native.sdxLlmDestroyRuntime(runtime)
                    check(status == STATUS_OK) {
                        "SDX runtime destroy failed (status=$status)"
                    }
                }
            )
            closeSteps.forEach { (checkpoint, closeStep) ->
                try {
                    operation.checkpoint(checkpoint)
                } catch (checkpointFailure: Throwable) {
                    if (firstFailure == null) {
                        firstFailure = checkpointFailure
                        firstFailureCheckpoint = checkpoint
                    } else {
                        firstFailure?.addSuppressed(checkpointFailure)
                    }
                }
                try {
                    closeStep()
                } catch (closeFailure: Throwable) {
                    if (firstFailure == null) {
                        firstFailure = closeFailure
                        firstFailureCheckpoint = checkpoint
                    } else {
                        firstFailure?.addSuppressed(closeFailure)
                    }
                }
            }
            val failure = firstFailure
            if (failure == null) {
                operation.complete()
                return
            }
            firstFailureCheckpoint?.let { checkpoint ->
                try {
                    operation.checkpoint(checkpoint)
                } catch (checkpointFailure: Throwable) {
                    failure.addSuppressed(checkpointFailure)
                }
            }
            throw failure
        }
    }
}
