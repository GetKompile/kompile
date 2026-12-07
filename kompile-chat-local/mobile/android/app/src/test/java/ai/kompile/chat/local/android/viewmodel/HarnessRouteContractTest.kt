package ai.kompile.chat.local.android.viewmodel

import ai.kompile.chat.local.android.harness.HarnessConfigUi
import ai.kompile.chat.local.android.harness.HarnessJsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests for mobile harness route selection (local SDX vs peer vs cloud).
 */
class HarnessRouteContractTest {

    @Test
    fun defaultConfigStaysOnLocalSdxRoute() {
        val cfg = HarnessConfigUi()
        assertTrue(cfg.isLocalRoute)
        assertFalse(cfg.isPeerRoute)
        assertEquals("kompile-local", cfg.provider)
    }

    @Test
    fun peerAndCloudRoutesAreDistinguishedCleanly() {
        val peerCfg = HarnessConfigUi(provider = "kompile-peer", model = "workstation/qwen")
        assertFalse(peerCfg.isLocalRoute)
        assertTrue(peerCfg.isPeerRoute)

        val cloudCfg = HarnessConfigUi(provider = "anthropic", model = "claude-sonnet-4-5")
        assertFalse(cloudCfg.isLocalRoute)
        assertFalse(cloudCfg.isPeerRoute)
    }

    @Test
    fun blankProviderInPersistedConfigFallsBackToLocalSdx() {
        val parsed = HarnessJsonParser.parseConfig(HarnessJsonParser.parseObject("""{"provider":""}"""))
        assertTrue(parsed.isLocalRoute)
        assertEquals("kompile-local", parsed.provider)
    }
}
