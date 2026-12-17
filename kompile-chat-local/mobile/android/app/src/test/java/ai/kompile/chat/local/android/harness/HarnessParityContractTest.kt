package ai.kompile.chat.local.android.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests verifying parsing of every Web Harness parity JSON payload on Android.
 */
class HarnessParityContractTest {

    @Test
    fun parsesSlashCommandsBudgetAndSessionState() {
        val cmds = HarnessParityJsonParser.parseSlashCommands(
            """{"ok":true,"commands":[{"name":"plan","command":"/plan","support":"SUPPORTED"},{"name":"review","command":"/review","support":"SKILL","description":"Code review"}]}"""
        )
        assertEquals(2, cmds.size)
        assertEquals("/plan", cmds[0].command)
        assertEquals("SKILL", cmds[1].support)

        val budget = HarnessParityJsonParser.parseContextBudget(
            """{"ok":true,"sessionId":"s1","estimatedTokens":12000,"contextWindowTokens":128000,"percentUsed":9.4,"autoCompactEnabled":true,"autoCompactThreshold":0.8}"""
        )
        assertEquals(12_000L, budget.estimatedTokens)
        assertEquals(128_000, budget.contextWindowTokens)
        assertTrue(budget.autoCompactEnabled)

        val state = HarnessParityJsonParser.parseSessionState(
            """{"ok":true,"sessionId":"s1","planMode":true,"thinking":"high","role":"architect"}"""
        )
        assertTrue(state.planMode)
        assertEquals("high", state.thinking)
        assertEquals("architect", state.role)
    }

    @Test
    fun parsesFailoverSafetyEnforcersLoopsQueueAndTodos() {
        val failover = HarnessParityJsonParser.parseFailover(
            """{"ok":true,"failover":{"enabled":true,"rungs":[{"provider":"openai","model":"gpt-4o-mini"}]}}"""
        )
        assertTrue(failover.enabled)
        assertEquals(1, failover.rungs.size)
        assertEquals("gpt-4o-mini", failover.rungs[0].model)

        val perms = HarnessParityJsonParser.parsePermissions(
            """{"ok":true,"data":{"rows":[{"key":"write","defaultLevel":"ask","effectiveLevel":"allow"}]}}"""
        )
        assertEquals(1, perms.size)
        assertEquals("allow", perms[0].effectiveLevel)

        val enf = HarnessParityJsonParser.parseEnforcers(
            """{"ok":true,"process":{"enabled":true,"bannedPatterns":["pkill -9"]},"build":{"enabled":true,"bannedPatterns":["mvn deploy"]},"judge":{"enabled":true,"mode":"remote"}}"""
        )
        assertEquals(listOf("mvn deploy"), enf.build.bannedPatterns)
        assertTrue(enf.judgeEnabled)

        val loops = HarnessParityJsonParser.parseLoops(
            """{"ok":true,"loops":[{"id":"l1","schedule":"15m","prompt":"/status","status":"ACTIVE","fireCount":2}]}"""
        )
        assertEquals(1, loops.size)
        assertEquals(2, loops[0].fireCount)

        val todos = HarnessParityJsonParser.parseTodos(
            """{"ok":true,"items":[{"id":"t1","subject":"Ship mobile parity","status":"in_progress","priority":"high"}]}"""
        )
        assertEquals("Ship mobile parity", todos[0].subject)
    }

    @Test
    fun parsesRemoteHostChannelsIntegrationsAndStorage() {
        val procs = HarnessParityJsonParser.parseRemoteProcesses(
            """{"ok":true,"processes":[{"processId":"p1","sessionId":"s1","kind":"command","state":"running","pid":1234,"command":"mvn test"}]}"""
        )
        assertEquals(1, procs.size)
        assertEquals(1234L, procs[0].pid)

        val terms = HarnessParityJsonParser.parseRemoteTerminals(
            """{"ok":true,"sessions":[{"id":"term-1","command":"/bin/bash","workingDirectory":"/proj","running":true,"lineCount":14}]}"""
        )
        assertTrue(terms[0].running)

        val comp = HarnessParityJsonParser.parseCompanions(
            """{"ok":true,"hostname":"workstation","contextualIntelligenceInstalled":true,"contextualIntelligenceRunning":true,"contextualIntelligenceUrl":"http://127.0.0.1:8083"}"""
        )
        assertTrue(comp.contextualIntelligenceRunning)

        val channels = HarnessParityJsonParser.parseChannelConnections(
            """{"ok":true,"connections":[{"name":"ops-bot","provider":"telegram","enabled":true,"status":"CONFIGURED","defaultTarget":"@ops"}]}"""
        )
        assertEquals("telegram", channels[0].provider)

        val storage = HarnessParityJsonParser.parseStorageOverview(
            """{"ok":true,"kompileHome":"/data/kompile","totalBytes":4096,"totalFormatted":"4.0 KB","subsystems":[{"name":"logs","bytes":2048,"formatted":"2.0 KB"}],"gcTargets":[{"id":"tmp","description":"Temp files","reversible":false,"defaultSelected":true,"scannedFormatted":"1.0 KB","reclaimableFormatted":"1.0 KB","items":3}]}"""
        )
        assertEquals("4.0 KB", storage.totalFormatted)
        assertEquals(1, storage.subsystems.size)
        assertFalse(storage.gcTargets[0].reversible)
    }
}
