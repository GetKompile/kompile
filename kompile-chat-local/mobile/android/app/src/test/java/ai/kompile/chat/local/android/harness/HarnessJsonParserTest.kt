package ai.kompile.chat.local.android.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessJsonParserTest {

    @Test
    fun parsesProvidersConfigAndCredentials() {
        val raw = """
            {
              "ok": true,
              "config": {
                "provider": "openai",
                "model": "gpt-4o-mini",
                "credentialName": "work",
                "defaultMemory": true
              },
              "providers": [
                {
                  "id": "kompile-local",
                  "label": "On-Device Local Model (SDX)",
                  "kind": "local",
                  "connected": true,
                  "supportsApiKey": false,
                  "interactiveLogin": false
                },
                {
                  "id": "openai",
                  "label": "OpenAI",
                  "kind": "oauth+api-key",
                  "oauthProvider": "openai-codex",
                  "connected": true,
                  "activeAccount": "work",
                  "supportsApiKey": true,
                  "interactiveLogin": true,
                  "loginMethods": ["browser", "device"],
                  "credentials": [
                    {"providerId": "openai", "name": "work", "type": "api_key", "active": true}
                  ]
                }
              ]
            }
        """.trimIndent()

        val (providers, config) = HarnessJsonParser.parseProviders(raw)
        assertEquals("openai", config.provider)
        assertEquals("gpt-4o-mini", config.model)
        assertFalse(config.isLocalRoute)
        assertEquals(2, providers.size)
        assertEquals("kompile-local", providers[0].id)
        assertEquals("openai", providers[1].id)
        assertTrue(providers[1].supportsApiKey)
        assertTrue(providers[1].interactiveLogin)
        assertEquals(listOf("browser", "device"), providers[1].loginMethods)
        assertEquals(1, providers[1].credentials.size)
        assertEquals("work", providers[1].credentials[0].name)
    }

    @Test
    fun parsesPeersDiscoveredPeersSourcesSkillsRolesMcpPluginsAndSessions() {
        val peers = HarnessJsonParser.parsePeers(
            """{"ok":true,"peers":[{"name":"gpu-box","address":"tls://192.168.1.50:7337","fingerprint":"abcd","validSyncPeer":true}]}"""
        )
        assertEquals(1, peers.size)
        assertEquals("gpu-box", peers[0].name)

        val discovered = HarnessJsonParser.parseDiscoveredPeers(
            """{"ok":true,"discovered":[{"suggestedName":"bazzite","hostname":"bazzite","address":"tls://192.168.1.204:7337"}]}"""
        )
        assertEquals(1, discovered.size)
        assertEquals("bazzite", discovered[0].suggestedName)

        val sources = HarnessJsonParser.parseSources(
            """{"ok":true,"data":{"sources":[{"name":"team-r2","type":"blob-store","ref":"r2","mode":"read-write","components":["memories","skills"]}]}}"""
        )
        assertEquals(1, sources.size)
        assertEquals(listOf("memories", "skills"), sources[0].components)

        val skills = HarnessJsonParser.parseSkills(
            """{"ok":true,"skills":[{"name":"review","displayName":"Review","description":"Code review","category":"code","builtIn":true}]}"""
        )
        assertEquals(1, skills.size)
        assertEquals("review", skills[0].name)

        val (roles, activeRole) = HarnessJsonParser.parseRoles(
            """{"ok":true,"activeRole":"architect","roles":[{"name":"architect","displayName":"Architect","description":"System design","category":"eng","builtIn":true,"active":true}]}"""
        )
        assertEquals("architect", activeRole)
        assertEquals(1, roles.size)

        val mcp = HarnessJsonParser.parseMcpServers(
            """{"ok":true,"servers":[{"name":"docs","scope":"user","transport":"http","endpoint":"https://docs.example.com/mcp"}]}"""
        )
        assertEquals(1, mcp.size)

        val plugins = HarnessJsonParser.parsePlugins(
            """{"ok":true,"plugins":[{"id":"builtin-knowledge","version":"1.0","capabilities":["knowledge"],"tools":[{"id":"memory"}]}]}"""
        )
        assertEquals(1, plugins.size)
        assertEquals(listOf("memory"), plugins[0].toolIds)

        val sessions = HarnessJsonParser.parseSessions(
            """{"ok":true,"sessions":[{"id":"mobile-1","title":"Audit","timestamp":"2026-12-02","agent":"openai","lastModified":1234}]}"""
        )
        assertEquals(1, sessions.size)
        assertEquals("Audit", sessions[0].title)
    }
}
