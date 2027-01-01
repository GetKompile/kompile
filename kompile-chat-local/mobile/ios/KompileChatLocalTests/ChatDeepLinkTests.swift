import XCTest
@testable import KompileChatLocal

final class ChatDeepLinkTests: XCTestCase {

    func testParsesNativeDeepLinksWebUrlsAndBareChatIds() {
        XCTAssertEqual(
            ChatDeepLink.parse("kompile://chat/mobile-a1b2c3d4"),
            ChatDeepLinkTarget(chatId: "mobile-a1b2c3d4")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("kompile://chat/sess-42?peer=dgx-spark&source=codex"),
            ChatDeepLinkTarget(chatId: "sess-42", peer: "dgx-spark", source: "codex")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("kompile://c/short-9"),
            ChatDeepLinkTarget(chatId: "short-9")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("kompile://peer/workstation/chat/remote-7"),
            ChatDeepLinkTarget(chatId: "remote-7", peer: "workstation", source: "kompile")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("http://workstation.tail883e56.ts.net:8081/#/chat/web-99"),
            ChatDeepLinkTarget(chatId: "web-99")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("http://100.64.0.1:8081/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=legacy-55"),
            ChatDeepLinkTarget(chatId: "legacy-55", peer: "local", source: "kompile")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("https://kompile.local/chat/direct-path-8?peer=spark&source=claude-code&mode=preview"),
            ChatDeepLinkTarget(chatId: "direct-path-8", peer: "spark", source: "claude-code", mode: "preview")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("http://127.0.0.1:8081/#/single-chat/adhoc-3"),
            ChatDeepLinkTarget(chatId: "adhoc-3")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("kourier-ksc-abc12345"),
            ChatDeepLinkTarget(chatId: "kourier-ksc-abc12345")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("kompile://kourier"),
            ChatDeepLinkTarget(chatId: "", route: "kourier")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("https://kompile.example/share/shr_public_42"),
            ChatDeepLinkTarget(chatId: "shr_public_42", route: "share")
        )
        XCTAssertEqual(
            ChatDeepLink.parse("http://host:8081/#/share/shr_public_42"),
            ChatDeepLinkTarget(chatId: "shr_public_42", route: "share")
        )
        XCTAssertNil(ChatDeepLink.parse(""))
        XCTAssertNil(ChatDeepLink.parse("../escape"))
        XCTAssertNil(ChatDeepLink.parse("kompile://chat/"))
    }

    func testBuildsCanonicalNativeDeepLinks() {
        XCTAssertEqual(ChatDeepLink.buildDeepLink(chatId: "mobile-1234"), "kompile://chat/mobile-1234")
        XCTAssertEqual(
            ChatDeepLink.buildDeepLink(chatId: "sess-7", peer: "dgx-spark", source: "kompile"),
            "kompile://chat/sess-7?peer=dgx-spark"
        )
        XCTAssertEqual(
            ChatDeepLink.buildDeepLink(chatId: "sess-7", peer: "dgx-spark", source: "codex"),
            "kompile://chat/sess-7?peer=dgx-spark&source=codex"
        )
    }
}
