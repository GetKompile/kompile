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
        assertEquals("Compiling accelerator plan…", activity?.title)
    }
}
