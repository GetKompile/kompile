import Foundation

/// Normalized destination parsed from a Kompile chat ID, Web Harness URL, or `kompile://` deep link.
struct ChatDeepLinkTarget: Equatable {
    let chatId: String
    var peer: String = ""
    var source: String = "kompile"
    var title: String = ""
    var workingDirectory: String = ""
    var mode: String = ""
    var route: String = "chat"
}

/// Shared parser and canonical builder for Kompile chat-ID links across Web Harness, Desktop
/// (`kompile://`), Android, and iOS.
enum ChatDeepLink {

    private static let allowedChatIdCharacters = CharacterSet(
        charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._:@-"
    )

    static func isValidChatId(_ value: String?) -> Bool {
        guard let clean = value?.trimmingCharacters(in: .whitespacesAndNewlines), !clean.isEmpty else {
            return false
        }
        if clean.contains("..") {
            return false
        }
        return clean.unicodeScalars.allSatisfy { allowedChatIdCharacters.contains($0) }
    }

    static func parse(_ url: URL) -> ChatDeepLinkTarget? {
        parse(url.absoluteString)
    }

    /// Parses any of:
    /// - `kompile://chat/<chatId>[?peer=<peer>&source=<source>]`
    /// - `kompile://c/<chatId>[?...]`
    /// - `kompile://peer/<peer>/chat/<chatId>[?source=<source>]`
    /// - `kompile://chat?sessionId=<chatId>[&peer=...&source=...]`
    /// - `kompile://kourier`
    /// - `http(s)://<host>[:port]/#/chat/<chatId>[?...]`
    /// - `http(s)://<host>[:port]/#/chat?sessionId=<chatId>[&...]`
    /// - `http(s)://<host>[:port]/#/single-chat/<chatId>`
    /// - `http(s)://<host>[:port]/chat/<chatId>[?...]`
    /// - Bare chat ID (e.g. `mobile-a1b2c3d4`)
    static func parse(_ raw: String?) -> ChatDeepLinkTarget? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return nil
        }

        let lower = trimmed.lowercased()
        if lower.hasPrefix("kompile://") {
            let rest = String(trimmed.dropFirst("kompile://".count))
            if rest.trimmingCharacters(in: CharacterSet(charactersIn: "/")).lowercased() == "kourier" {
                return ChatDeepLinkTarget(chatId: "", route: "kourier")
            }
            return parsePathAndQuery(rest)
        }

        if lower.hasPrefix("http://") || lower.hasPrefix("https://") {
            guard let schemeRange = trimmed.range(of: "://") else { return nil }
            let afterScheme = String(trimmed[schemeRange.upperBound...])
            if let hashIdx = afterScheme.firstIndex(of: "#") {
                let hashPart = String(afterScheme[afterScheme.index(after: hashIdx)...])
                    .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                if let fromHash = parsePathAndQuery(hashPart) {
                    return fromHash
                }
            }
            if let slashIdx = afterScheme.firstIndex(of: "/") {
                let endIdx = afterScheme.firstIndex(of: "#") ?? afterScheme.endIndex
                if slashIdx < endIdx {
                    let pathPart = String(afterScheme[afterScheme.index(after: slashIdx)..<endIdx])
                    return parsePathAndQuery(pathPart)
                }
            }
            return nil
        }

        if trimmed.hasPrefix("#") || trimmed.hasPrefix("/") {
            let stripped = trimmed.trimmingCharacters(in: CharacterSet(charactersIn: "/#"))
            return parsePathAndQuery(stripped)
        }

        if isValidChatId(trimmed) {
            return ChatDeepLinkTarget(chatId: trimmed)
        }
        return nil
    }

    /// Builds a canonical native deep link:
    /// `kompile://chat/<encodedChatId>[?peer=<peer>&source=<source>]`.
    static func buildDeepLink(
        chatId: String,
        peer: String = "",
        source: String = ""
    ) -> String {
        let cleanId = chatId.trimmingCharacters(in: .whitespacesAndNewlines)
        var result = "kompile://chat/\(encodePathSegment(cleanId))"
        let cleanPeer = peer.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanSource = source.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        var queryParts: [String] = []
        if !cleanPeer.isEmpty && cleanPeer.lowercased() != "local" {
            queryParts.append("peer=\(encodeQueryValue(cleanPeer))")
        }
        if !cleanSource.isEmpty && cleanSource != "kompile" {
            queryParts.append("source=\(encodeQueryValue(cleanSource))")
        }
        if !queryParts.isEmpty {
            result += "?" + queryParts.joined(separator: "&")
        }
        return result
    }

    private static func parsePathAndQuery(_ pathAndQuery: String) -> ChatDeepLinkTarget? {
        let pathPart: String
        let queryPart: String
        if let qIdx = pathAndQuery.firstIndex(of: "?") {
            pathPart = String(pathAndQuery[..<qIdx])
            queryPart = String(pathAndQuery[pathAndQuery.index(after: qIdx)...])
        } else {
            pathPart = pathAndQuery
            queryPart = ""
        }

        let trimmedPath = pathPart.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let segments = trimmedPath
            .split(separator: "/")
            .map { decodePercent(String($0)) }
        let query = parseQueryParams(queryPart)

        var chatId = ""
        var peer = (query["peer"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let rawSource = (query["source"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let source = rawSource.isEmpty ? "kompile" : rawSource
        let title = (query["title"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let workingDirectory = (query["workingDirectory"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let mode = (query["mode"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        var route = "chat"

        if segments.count >= 2 && segments[0] == "share" {
            chatId = segments[1]
            route = "share"
        } else if segments.count >= 2 && (segments[0] == "chat" || segments[0] == "c" || segments[0] == "single-chat") {
            chatId = segments[1]
        } else if segments.count >= 4 && segments[0] == "peer" && (segments[2] == "chat" || segments[2] == "c") {
            if peer.isEmpty {
                peer = segments[1]
            }
            chatId = segments[3]
        } else {
            let fromChatId = (query["chatId"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let fromSessionId = (query["sessionId"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            chatId = fromChatId.isEmpty ? fromSessionId : fromChatId
        }

        let cleanId = chatId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidChatId(cleanId) else { return nil }
        return ChatDeepLinkTarget(
            chatId: cleanId,
            peer: peer,
            source: source,
            title: title,
            workingDirectory: workingDirectory,
            mode: mode,
            route: route
        )
    }

    private static func parseQueryParams(_ query: String) -> [String: String] {
        guard !query.isEmpty else { return [:] }
        var result: [String: String] = [:]
        for pair in query.split(separator: "&") {
            let parts = pair.split(separator: "=", maxSplits: 1)
            guard let first = parts.first else { continue }
            let key = decodePercent(String(first)).trimmingCharacters(in: .whitespacesAndNewlines)
            let value = parts.count > 1 ? decodePercent(String(parts[1])) : ""
            if !key.isEmpty && result[key] == nil {
                result[key] = value
            }
        }
        return result
    }

    private static func decodePercent(_ value: String) -> String {
        let plusDecoded = value.replacingOccurrences(of: "+", with: " ")
        return plusDecoded.removingPercentEncoding ?? plusDecoded
    }

    private static func encodePathSegment(_ value: String) -> String {
        var allowed = CharacterSet.urlPathAllowed
        allowed.remove(charactersIn: "/?#")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }

    private static func encodeQueryValue(_ value: String) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&=?#+")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }
}
