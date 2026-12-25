package ai.kompile.chat.local.android.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DspLiveActivityReaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesNnapiSegmentCompilationAndCommittedCount() {
        val tail = """
            NNAPI_DEVICE_COMPILATION_COMMITTED device=google-edgetpu seg[0-0]
            NNAPI_DEVICE_COMPILATION_COMMITTED device=google-edgetpu seg[1-1]
            NNAPI_PHASE compilation_finish_begin seg[14-14]
        """.trimIndent()

        val activity = DspLiveActivityReader.parseActivityFromText(tail)

        assertNotNull(activity)
        assertEquals("Compiling Edge TPU segment [14-14]…", activity?.title)
        assertTrue(activity?.detail.orEmpty().contains("2 compiled"))
    }

    @Test
    fun parsesPrefillAndDecodeMilestones() {
        val prefill = DspLiveActivityReader.parseActivityFromText(
            "SDX_PHASE_BEGIN phase=prefill prompt_tokens=37 cache_capacity=512"
        )
        assertEquals("Processing prompt (37 tokens)…", prefill?.title)

        val decode = DspLiveActivityReader.parseActivityFromText(
            "SDX_PHASE_BEGIN phase=prefill prompt_tokens=37\nSDX_PHASE_BEGIN phase=native_decode steps=128"
        )
        assertEquals("Decoding response…", decode?.title)
    }

    @Test
    fun parsesFixedPlanConvergencePass() {
        val activity = DspLiveActivityReader.parseActivityFromText(
            "SDX_FIXED_PLAN_CONVERGENCE pass=2/6 plan_phase=1 execution_count=2"
        )
        assertEquals("Warming up decode plan (pass 2/6)…", activity?.title)
    }

    @Test
    fun detectsFreshDspCacheWritesWhenDiagnosticsFileAbsent() {
        val missingDiag = File(tempFolder.root, "dsp-diagnostics.json")
        val cacheRoot = tempFolder.newFolder("dsp-cache")
        val turnStart = System.currentTimeMillis() - 500L

        assertNull(DspLiveActivityReader.inspect(missingDiag, cacheRoot, turnStart + 10_000L))

        val driverDir = File(cacheRoot, "nnapi-driver").apply { mkdirs() }
        val artifact = File(driverDir, "seg-0.bin").apply { writeText("compiled") }
        artifact.setLastModified(turnStart + 100L)

        val activity = DspLiveActivityReader.inspect(missingDiag, cacheRoot, turnStart)
        assertNotNull(activity)
        assertEquals(InferenceStageKind.DSP_COMPILE, activity?.stage)
        assertTrue(activity?.title.orEmpty().startsWith("Compiling accelerator plan"))
        assertEquals(1, activity?.compiledShaders)
    }

    @Test
    fun parsesStructuredLivePhaseJsonAcrossAllStages() {
        val compile = DspLiveActivityReader.parseLivePhaseJson(
            """{"phase":"dsp_compile","source":"native","detail":"Vulkan shader: ggml_qmatmul","compiled":42,"cached":83,"ts_ms":1000}"""
        )
        assertNotNull(compile)
        assertEquals(InferenceStageKind.DSP_COMPILE, compile?.stage)
        assertEquals("Compiling DSP / shaders (42 compiled, 83 cached)…", compile?.title)
        assertEquals(42, compile?.compiledShaders)
        assertEquals(83, compile?.cachedShaders)

        val warmup = DspLiveActivityReader.parseLivePhaseJson(
            """{"phase":"plan_warmup","source":"native","pass":2,"total_passes":6,"ts_ms":1001}"""
        )
        assertNotNull(warmup)
        assertEquals(InferenceStageKind.PLAN_WARMUP, warmup?.stage)
        assertEquals("Warming up decode plan (pass 2/6)…", warmup?.title)

        val prefill = DspLiveActivityReader.parseLivePhaseJson(
            """{"phase":"prefill","source":"native","prompt_tokens":72,"prefill_done":24,"ts_ms":1002}"""
        )
        assertNotNull(prefill)
        assertEquals(InferenceStageKind.PREFILL, prefill?.stage)
        assertEquals("Prefill (24/72 tokens)…", prefill?.title)
        assertEquals(72, prefill?.promptTokens)
        assertEquals(24, prefill?.prefillCompletedTokens)

        val decode = DspLiveActivityReader.parseLivePhaseJson(
            """{"phase":"decode","source":"native","emitted_tokens":19,"max_tokens":512,"ts_ms":1003}"""
        )
        assertNotNull(decode)
        assertEquals(InferenceStageKind.DECODE, decode?.stage)
        assertEquals("Decoding response (19 tokens)…", decode?.title)
        assertEquals(19, decode?.emittedTokens)
    }

    @Test
    fun parsesVulkanPipelineCacheCompilationTraceLines() {
        val tail = """
            VulkanPipelineCache: cache HIT for op 'rms_norm'
            VulkanPipelineCache: cache MISS for op 'ggml_qmatmul'
            VulkanPipelineCache: MLIR→SPIR-V OK (1024 words, 4 bindings, 2 oracle answers)
        """.trimIndent()

        val activity = DspLiveActivityReader.parseActivityFromText(tail)
        assertNotNull(activity)
        assertEquals(InferenceStageKind.DSP_COMPILE, activity?.stage)
        assertEquals(1, activity?.compiledShaders)
        assertEquals(1, activity?.cachedShaders)
    }

    @Test
    fun formatsRuntimeMemorySummaryWithGpuAndSwap() {
        assertEquals(
            "Mem 2.34 GB (GPU 1.69 GB · Swap 560 MB)",
            RuntimeMemoryReader.formatMemorySummary(
                totalPssKb = 2_453_667,
                graphicsKb = 1_770_620,
                swapKb = 573_440,
            )
        )
        assertEquals(
            "Mem 512 MB",
            RuntimeMemoryReader.formatMemorySummary(
                totalPssKb = 524_288,
                graphicsKb = 0,
                swapKb = 0,
            )
        )
        val (rssKb, swapKb) = RuntimeMemoryReader.parseProcStatusKb(
            """
            Name:   sdx_model_runtime
            VmRSS:   2128052 kB
            RssFile: 1873428 kB
            VmSwap:   380412 kB
            """.trimIndent()
        )
        assertEquals(2_128_052, rssKb)
        assertEquals(380_412, swapKb)
        assertEquals(
            "Mem 2.03 GB (Swap 371 MB)",
            RuntimeMemoryReader.formatMemorySummary(rssKb, 0, swapKb)
        )
    }
}
