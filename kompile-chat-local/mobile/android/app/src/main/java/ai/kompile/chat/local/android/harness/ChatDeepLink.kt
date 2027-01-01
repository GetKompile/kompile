package ai.kompile.chat.local.android.harness

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Normalized destination parsed from a Kompile chat ID, Web Harness URL, or {@code kompile://}
 * deep link.
 */
data class ChatDeepLinkTarget(
    val chatId: String,
    val peer: String = "",
    val source: String = "kompile",
    val title: String = "",
    val workingDirectory: String = "",
    val mode: String = "",
    val route: String = "chat",
)

/**
 * Pure-JVM parser and canonical builder for Kompile chat-ID links shared across Web Harness,
 * Desktop ({@code kompile://}), Android, and iOS.
 */
object ChatDeepLink {

    private val SAFE_CHAT_ID_REGEX = Regex("^[A-Za-z0-9._:@-]+$")

    fun isValidChatId(value: String?): Boolean {
        val clean = value?.trim().orEmpty()
        return clean.isNotEmpty() && !clean.contains("..") && SAFE_CHAT_ID_REGEX.matches(clean)
    }

    /**
     * Parses any of:
     * - {@code kompile://chat/<chatId>[?peer=<peer>&source=<source>]}
     * - {@code kompile://c/<chatId>[?...]}
     * - {@code kompile://peer/<peer>/chat/<chatId>[?source=<source>]}
     * - {@code kompile://chat?sessionId=<chatId>[&peer=...&source=...]}
     * - {@code kompile://kourier}
     * - {@code http(s)://<host>[:port]/#/chat/<chatId>[?...]}
     * - {@code http(s)://<host>[:port]/#/chat?sessionId=<chatId>[&...]}
     * - {@code http(s)://<host>[:port]/#/single-chat/<chatId>}
     * - {@code http(s)://<host>[:port]/chat/<chatId>[?...]}
     * - Bare chat ID (e.g. {@code mobile-a1b2c3d4})
     */
    fun parse(raw: String?): ChatDeepLinkTarget? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val lower = trimmed.lowercase()
        if (lower.startsWith("kompile://")) {
            val rest = trimmed.substring("kompile://".length)
            if (rest.trim('/').lowercase() == "kourier") {
                return ChatDeepLinkTarget(chatId = "", route = "kourier")
            }
            return parsePathAndQuery(rest)
        }

        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val afterScheme = trimmed.substringAfter("://")
            val slashIdx = afterScheme.indexOf('/')
            val hashIdx = afterScheme.indexOf('#')
            if (hashIdx >= 0) {
                val hashPart = afterScheme.substring(hashIdx + 1).trimStart('/')
                val fromHash = parsePathAndQuery(hashPart)
                if (fromHash != null) return fromHash
            }
            if (slashIdx >= 0) {
                val pathEnd = if (hashIdx > slashIdx) hashIdx else afterScheme.length
                val pathPart = afterScheme.substring(slashIdx + 1, pathEnd)
                return parsePathAndQuery(pathPart)
            }
            return null
        }

        if (trimmed.startsWith("#") || trimmed.startsWith("/")) {
            return parsePathAndQuery(trimmed.trimStart('/', '#').trimStart('/'))
        }

        if (isValidChatId(trimmed)) {
            return ChatDeepLinkTarget(chatId = trimmed)
        }
        return null
    }

    /**
     * Builds a canonical native deep link:
     * {@code kompile://chat/<encodedChatId>[?peer=<peer>&source=<source>]}.
     */
    fun buildDeepLink(
        chatId: String,
        peer: String = "",
        source: String = "",
    ): String {
        val cleanId = chatId.trim()
        val sb = StringBuilder("kompile://chat/").append(encodePathSegment(cleanId))
        val cleanPeer = peer.trim()
        val cleanSource = source.trim().lowercase()
        var hasQuery = false
        if (cleanPeer.isNotEmpty() && !cleanPeer.equals("local", ignoreCase = true)) {
            sb.append("?peer=").append(encodeQuery(cleanPeer))
            hasQuery = true
        }
        if (cleanSource.isNotEmpty() && cleanSource != "kompile") {
            sb.append(if (hasQuery) "&source=" else "?source=").append(encodeQuery(cleanSource))
        }
        return sb.toString()
    }

    private fun parsePathAndQuery(pathAndQuery: String): ChatDeepLinkTarget? {
        val qIdx = pathAndQuery.indexOf('?')
        val pathPart = (if (qIdx >= 0) pathAndQuery.substring(0, qIdx) else pathAndQuery).trim('/')
        val queryPart = if (qIdx >= 0) pathAndQuery.substring(qIdx + 1) else ""
        val query = parseQueryParams(queryPart)
        val segments = pathPart.split('/').filter { it.isNotEmpty() }.map { safeDecode(it) }

        var chatId = ""
        var peer = query["peer"].orEmpty().trim()
        val source = query["source"].orEmpty().trim().lowercase().ifEmpty { "kompile" }
        val title = query["title"].orEmpty().trim()
        val workingDirectory = query["workingDirectory"].orEmpty().trim()
        val mode = query["mode"].orEmpty().trim().lowercase()
        var route = "chat"

        when {
            segments.size >= 2 && segments[0] == "share" -> {
                chatId = segments[1]
                route = "share"
            }
            segments.size >= 2 && (segments[0] == "chat" || segments[0] == "c" || segments[0] == "single-chat") -> {
                chatId = segments[1]
            }
            segments.size >= 4 && segments[0] == "peer" && (segments[2] == "chat" || segments[2] == "c") -> {
                if (peer.isEmpty()) peer = segments[1]
                chatId = segments[3]
            }
            segments.isNotEmpty() && (segments[0] == "chat" || segments[0] == "c" || segments[0] == "single-chat") -> {
                chatId = query["chatId"].orEmpty().ifBlank { query["sessionId"].orEmpty() }
            }
            else -> {
                chatId = query["chatId"].orEmpty().ifBlank { query["sessionId"].orEmpty() }
            }
        }

        val cleanId = chatId.trim()
        if (!isValidChatId(cleanId)) return null
        return ChatDeepLinkTarget(
            chatId = cleanId,
            peer = peer,
            source = source,
            title = title,
            workingDirectory = workingDirectory,
            mode = mode,
            route = route,
        )
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val key = safeDecode(if (eq >= 0) pair.substring(0, eq) else pair).trim()
            val value = if (eq >= 0) safeDecode(pair.substring(eq + 1)) else ""
            if (key.isNotEmpty() && !result.containsKey(key)) {
                result[key] = value
            }
        }
        return result
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun safeDecode(value: String): String =
        runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrDefault(value)
}
