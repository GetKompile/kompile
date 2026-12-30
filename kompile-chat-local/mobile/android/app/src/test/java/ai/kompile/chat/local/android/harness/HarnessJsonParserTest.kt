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

    @Test
    fun parsesPeerChatsAndPeerChatTranscript() {
        val listRaw = """
            {
              "ok": true,
              "peersQueried": ["workstation", "laptop"],
              "total": 1,
              "count": 1,
              "peerErrors": ["laptop: Remote chat browsing is disabled on this peer"],
              "chats": [
                {
                  "peer": "workstation",
                  "sessionId": "sess-42",
                  "source": "kompile",
                  "sourceDisplayName": "Kompile",
                  "title": "Optimize G3 NNAPI kernels",
                  "agent": "codex",
                  "messageCount": 14,
                  "lastModifiedMillis": 1766399000000,
                  "workingDirectory": "/home/user/kompile",
                  "projectName": "kompile",
                  "model": "gpt-5",
                  "provider": "openai",
                  "thinkingLevel": "high",
                  "liveActive": true,
                  "activeReason": "recently_updated"
                }
              ]
            }
        """.trimIndent()

        val listed = HarnessJsonParser.parsePeerChats(listRaw)
        assertEquals(listOf("workstation", "laptop"), listed.peersQueried)
        assertEquals(1, listed.total)
        assertEquals(1, listed.chats.size)
        assertEquals(1, listed.peerErrors.size)
        val summary = listed.chats[0]
        assertEquals("workstation", summary.peer)
        assertEquals("sess-42", summary.sessionId)
        assertEquals("Kompile", summary.sourceDisplayName)
        assertEquals("Optimize G3 NNAPI kernels", summary.title)
        assertEquals(14, summary.messageCount)
        assertEquals("kompile", summary.projectName)
        assertTrue(summary.liveActive)

        val readRaw = """
            {
              "ok": true,
              "peer": "workstation",
              "sessionId": "sess-42",
              "source": "kompile",
              "sourceDisplayName": "Kompile",
              "title": "Optimize G3 NNAPI kernels",
              "workingDirectory": "/home/user/kompile",
              "projectName": "kompile",
              "totalTurns": 14,
              "startIndex": 12,
              "hasMore": true,
              "nextBefore": 12,
              "externallyActive": true,
              "activeReason": "lock_held",
              "metadata": {
                "provider": "openai",
                "model": "gpt-5",
                "thinkingLevel": "high",
                "route": "Kompile · openai / gpt-5"
              },
              "turns": [
                {
                  "role": "user",
                  "content": "Check execution.log",
                  "timestamp": "2026-12-22T10:00:00Z",
                  "streaming": false,
                  "toolUses": []
                },
                {
                  "role": "assistant",
                  "content": "Found NNAPI burst bottleneck.",
                  "thinking": "Inspecting timing breakdown first.",
                  "timestamp": "2026-12-22T10:00:05Z",
                  "streaming": false,
                  "toolUses": [
                    {
                      "callId": "call-1",
                      "tool": "read",
                      "toolName": "read",
                      "status": "completed",
                      "ok": true,
                      "detail": {
                        "displayName": "Read execution.log",
                        "preview": "SDX_LOAD=73s"
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val transcript = HarnessJsonParser.parsePeerChatTranscript(readRaw)
        assertEquals("workstation", transcript.peer)
        assertEquals("sess-42", transcript.sessionId)
        assertEquals(14, transcript.totalTurns)
        assertEquals(12, transcript.startIndex)
        assertTrue(transcript.hasMore)
        assertEquals(12, transcript.nextBefore)
        assertTrue(transcript.externallyActive)
        assertEquals("gpt-5", transcript.model)
        assertEquals("Kompile · openai / gpt-5", transcript.route)
        assertEquals(2, transcript.turns.size)
        assertEquals("Inspecting timing breakdown first.", transcript.turns[1].thinking)
        assertEquals(1, transcript.turns[1].toolUses.size)
        assertEquals("Read execution.log", transcript.turns[1].toolUses[0].displayName)
        assertEquals("SDX_LOAD=73s", transcript.turns[1].toolUses[0].preview)
        assertEquals(true, transcript.turns[1].toolUses[0].ok)
    }

    @Test
    fun parsesPeerComputerScreenshotAndErrorPayload() {
        val okRaw = """
            {
              "ok": true,
              "hostname": "spark",
              "action": "screenshot",
              "backend": "docker-vnc",
              "available": true,
              "sandboxed": true,
              "screenWidth": 1920,
              "screenHeight": 1080,
              "detail": "Docker sandbox ready",
              "output": "Captured 1920x1080",
              "image": {
                "mimeType": "image/jpeg",
                "dataUrl": "data:image/jpeg;base64,AAAA",
                "width": 1280,
                "height": 720
              }
            }
        """.trimIndent()
        val parsed = HarnessJsonParser.parsePeerComputer(okRaw, "spark")
        assertTrue(parsed.ok)
        assertEquals("spark", parsed.peer)
        assertEquals("docker-vnc", parsed.backend)
        assertTrue(parsed.available)
        assertTrue(parsed.sandboxed)
        assertEquals(1920, parsed.screenWidth)
        assertEquals(1080, parsed.screenHeight)
        assertEquals("image/jpeg", parsed.imageMimeType)
        assertEquals("AAAA", parsed.imageBase64)
        assertEquals(1280, parsed.imageWidth)

        val errRaw = """{"ok":false,"error":"Host control disabled on peer"}"""
        val errParsed = HarnessJsonParser.parsePeerComputer(errRaw, "spark")
        assertFalse(errParsed.ok)
        assertEquals("Host control disabled on peer", errParsed.error)
    }

    @Test
    fun parsesWebModelRunnerStatus() {
        val raw = """
            {
              "ok": true,
              "bundledWasmAvailable": true,
              "bundledWasmBytes": 2370381,
              "spirvInBrowserCompiler": true,
              "running": true,
              "url": "http://127.0.0.1:41234/",
              "port": 41234,
              "modelPath": "/models/qwen.sdz",
              "totalSdzModels": 1,
              "webReadyModels": 1,
              "models": [
                {
                  "id": "qwen.sdz",
                  "path": "/models/qwen.sdz",
                  "hasWebPlan": true,
                  "shaderFormat": "spirv",
                  "sdnbShardCount": 1,
                  "archiveBytes": 1048576
                }
              ]
            }
        """.trimIndent()
        val parsed = HarnessJsonParser.parseWebModelRunnerStatus(raw)
        assertTrue(parsed.bundledWasmAvailable)
        assertEquals(2_370_381L, parsed.bundledWasmBytes)
        assertTrue(parsed.spirvInBrowserCompiler)
        assertTrue(parsed.running)
        assertEquals(41234, parsed.port)
        assertEquals(1, parsed.models.size)
        assertTrue(parsed.models[0].hasWebPlan)
        assertEquals("spirv", parsed.models[0].shaderFormat)
    }

    @Test
    fun parsesPeerModelDiscoveryWithDiagnosticsAndPeerChatResume() {
        val modelsRaw = """
            {
              "ok": true,
              "provider": "kompile-peer",
              "status": "SUCCESS",
              "message": "Found 1 peer model.",
              "models": [
                {
                  "id": "spark/Qwen/Qwen2.5-7B-Instruct-GGUF",
                  "qualifiedId": "spark/Qwen/Qwen2.5-7B-Instruct-GGUF",
                  "remoteModelId": "Qwen/Qwen2.5-7B-Instruct-GGUF",
                  "name": "Qwen/Qwen2.5-7B-Instruct-GGUF",
                  "peer": "spark",
                  "contextWindow": 32768,
                  "variants": ["off", "low", "high"]
                }
              ],
              "peerErrors": [
                "workstation: Remote local-model serving is disabled on this peer."
              ]
            }
        """.trimIndent()

        val discovery = HarnessJsonParser.parseModelDiscovery(modelsRaw)
        assertEquals("SUCCESS", discovery.status)
        assertEquals("Found 1 peer model.", discovery.message)
        assertEquals(1, discovery.models.size)
        assertEquals("spark/Qwen/Qwen2.5-7B-Instruct-GGUF", discovery.models[0].id)
        assertEquals("spark", discovery.models[0].peer)
        assertEquals("Qwen/Qwen2.5-7B-Instruct-GGUF", discovery.models[0].displayName)
        assertEquals(32768, discovery.models[0].contextWindow)
        assertEquals(listOf("off", "low", "high"), discovery.models[0].variants)
        assertEquals(1, discovery.peerErrors.size)
        assertTrue(discovery.peerErrors[0].contains("workstation"))

        val resumeRaw = """
            {
              "ok": true,
              "peer": "spark",
              "remoteSessionId": "sess-42",
              "source": "kompile",
              "reused": false,
              "turnsImported": 6,
              "chat": {
                "id": "local-uuid-42",
                "name": "Investigate CUDA OOM",
                "route": "peer:spark"
              }
            }
        """.trimIndent()

        val resumed = HarnessJsonParser.parsePeerChatResume(resumeRaw)
        assertEquals("spark", resumed.peer)
        assertEquals("sess-42", resumed.remoteSessionId)
        assertEquals("local-uuid-42", resumed.localSessionId)
        assertEquals("Investigate CUDA OOM", resumed.title)
        assertEquals(6, resumed.turnsImported)
        assertFalse(resumed.reused)
    }
}
