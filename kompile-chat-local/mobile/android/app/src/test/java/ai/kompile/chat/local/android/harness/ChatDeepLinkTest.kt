package ai.kompile.chat.local.android.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatDeepLinkTest {

    @Test
    fun parsesNativeDeepLinksWebUrlsAndBareChatIds() {
        assertEquals(
            ChatDeepLinkTarget(chatId = "mobile-a1b2c3d4"),
            ChatDeepLink.parse("kompile://chat/mobile-a1b2c3d4"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "sess-42", peer = "dgx-spark", source = "codex"),
            ChatDeepLink.parse("kompile://chat/sess-42?peer=dgx-spark&source=codex"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "short-9"),
            ChatDeepLink.parse("kompile://c/short-9"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "remote-7", peer = "workstation", source = "kompile"),
            ChatDeepLink.parse("kompile://peer/workstation/chat/remote-7"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "web-99"),
            ChatDeepLink.parse("http://workstation.tail883e56.ts.net:8081/#/chat/web-99"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "legacy-55", peer = "local", source = "kompile"),
            ChatDeepLink.parse("http://100.64.0.1:8081/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=legacy-55"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "direct-path-8", peer = "spark", source = "claude-code", mode = "preview"),
            ChatDeepLink.parse("https://kompile.local/chat/direct-path-8?peer=spark&source=claude-code&mode=preview"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "adhoc-3"),
            ChatDeepLink.parse("http://127.0.0.1:8081/#/single-chat/adhoc-3"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "kourier-ksc-abc12345"),
            ChatDeepLink.parse("kourier-ksc-abc12345"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "", route = "kourier"),
            ChatDeepLink.parse("kompile://kourier"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "shr_public_42", route = "share"),
            ChatDeepLink.parse("https://kompile.example/share/shr_public_42"),
        )
        assertEquals(
            ChatDeepLinkTarget(chatId = "shr_public_42", route = "share"),
            ChatDeepLink.parse("http://host:8081/#/share/shr_public_42"),
        )
        assertNull(ChatDeepLink.parse(""))
        assertNull(ChatDeepLink.parse("../escape"))
        assertNull(ChatDeepLink.parse("kompile://chat/"))
    }

    @Test
    fun buildsCanonicalNativeDeepLinks() {
        assertEquals("kompile://chat/mobile-1234", ChatDeepLink.buildDeepLink("mobile-1234"))
        assertEquals(
            "kompile://chat/sess-7?peer=dgx-spark",
            ChatDeepLink.buildDeepLink("sess-7", peer = "dgx-spark", source = "kompile"),
        )
        assertEquals(
            "kompile://chat/sess-7?peer=dgx-spark&source=codex",
            ChatDeepLink.buildDeepLink("sess-7", peer = "dgx-spark", source = "codex"),
        )
    }
}
