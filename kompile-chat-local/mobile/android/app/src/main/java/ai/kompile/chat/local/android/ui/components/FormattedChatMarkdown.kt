package ai.kompile.chat.local.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class InjectedContextBlock(
    val tag: String,
    val content: String,
)

data class ParsedChatTurnText(
    val injectedBlocks: List<InjectedContextBlock>,
    val visibleText: String,
)

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class BulletItem(val marker: String, val text: String) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object Divider : MarkdownBlock
}

/**
 * Pure-JVM parser for harness injected-context tags and Markdown blocks so mobile chat bubbles
 * and peer chat transcripts render with clean structured typography without external libraries.
 */
object ChatMarkdownParser {

    private val INJECTED_TAG_NAMES = listOf(
        "memory_context",
        "kompile_reminders",
        "system-reminder",
        "context_summary",
    )

    private val INJECTED_BLOCK_REGEX = Regex(
        pattern = "<(${INJECTED_TAG_NAMES.joinToString("|")})>([\\s\\S]*?)</\\1>",
        options = setOf(RegexOption.IGNORE_CASE),
    )

    private val USER_REQUEST_TAG_REGEX = Regex(
        pattern = "</?USER_REQUEST>",
        options = setOf(RegexOption.IGNORE_CASE),
    )

    private val ADDITIONAL_METADATA_REGEX = Regex(
        pattern = "<ADDITIONAL_METADATA>[\\s\\S]*?</ADDITIONAL_METADATA>",
        options = setOf(RegexOption.IGNORE_CASE),
    )

    private val HEADING_REGEX = Regex("^\\s*(#{1,6})\\s+(.+?)\\s*#*$")
    private val BULLET_REGEX = Regex("^\\s*[-*•]\\s+(.+)$")
    private val ORDERED_REGEX = Regex("^\\s*(\\d+\\.)\\s+(.+)$")
    private val HR_REGEX = Regex("^\\s*([-*_])\\s*\\1\\s*\\1[-*_\\s]*$")
    private val TABLE_DIVIDER_REGEX = Regex("^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)+\\|?\\s*$")

    fun extractInjectedContext(raw: String): ParsedChatTurnText {
        if (raw.isBlank()) return ParsedChatTurnText(emptyList(), "")
        val blocks = mutableListOf<InjectedContextBlock>()
        var stripped = INJECTED_BLOCK_REGEX.replace(raw) { match ->
            val tag = match.groupValues[1]
            val body = match.groupValues[2].trim()
            if (body.isNotEmpty()) {
                blocks.add(InjectedContextBlock(tag = tag, content = body))
            }
            ""
        }
        stripped = ADDITIONAL_METADATA_REGEX.replace(stripped, "")
        stripped = USER_REQUEST_TAG_REGEX.replace(stripped, "")
        return ParsedChatTurnText(
            injectedBlocks = blocks,
            visibleText = stripped.trim(),
        )
    }

    fun parseBlocks(markdown: String): List<MarkdownBlock> {
        if (markdown.isBlank()) return emptyList()
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = mutableListOf<MarkdownBlock>()
        var i = 0
        val paragraphBuf = mutableListOf<String>()

        fun flushParagraph() {
            if (paragraphBuf.isNotEmpty()) {
                val joined = paragraphBuf.joinToString("\n").trim()
                if (joined.isNotEmpty()) {
                    out.add(MarkdownBlock.Paragraph(joined))
                }
                paragraphBuf.clear()
            }
        }

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // Blank line separates paragraphs
            if (trimmed.isEmpty()) {
                flushParagraph()
                i++
                continue
            }

            // Fenced code block (```lang ... ```)
            if (trimmed.startsWith("```")) {
                flushParagraph()
                val lang = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size && lines[i].trim().startsWith("```")) {
                    i++
                }
                out.add(MarkdownBlock.CodeBlock(language = lang, code = codeLines.joinToString("\n")))
                continue
            }

            // Horizontal rule
            if (HR_REGEX.matches(line)) {
                flushParagraph()
                out.add(MarkdownBlock.Divider)
                i++
                continue
            }

            // Heading (# .. ######)
            val headingMatch = HEADING_REGEX.matchEntire(line)
            if (headingMatch != null) {
                flushParagraph()
                out.add(MarkdownBlock.Heading(level = headingMatch.groupValues[1].length, text = headingMatch.groupValues[2].trim()))
                i++
                continue
            }

            // Markdown table (header row + |---|---| divider + body rows)
            if (line.contains('|') && i + 1 < lines.size && TABLE_DIVIDER_REGEX.matches(lines[i + 1])) {
                flushParagraph()
                val headers = splitTableRow(line)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].trim().isNotEmpty() && lines[i].contains('|')) {
                    rows.add(splitTableRow(lines[i]))
                    i++
                }
                out.add(MarkdownBlock.Table(headers = headers, rows = rows))
                continue
            }

            // Blockquote (> ...)
            if (trimmed.startsWith(">")) {
                flushParagraph()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines.add(lines[i].trim().removePrefix(">").trimStart())
                    i++
                }
                out.add(MarkdownBlock.Quote(quoteLines.joinToString("\n").trim()))
                continue
            }

            // Unordered list item
            val bulletMatch = BULLET_REGEX.matchEntire(line)
            if (bulletMatch != null) {
                flushParagraph()
                out.add(MarkdownBlock.BulletItem(marker = "•", text = bulletMatch.groupValues[1].trim()))
                i++
                continue
            }

            // Ordered list item
            val orderedMatch = ORDERED_REGEX.matchEntire(line)
            if (orderedMatch != null) {
                flushParagraph()
                out.add(MarkdownBlock.BulletItem(marker = orderedMatch.groupValues[1], text = orderedMatch.groupValues[2].trim()))
                i++
                continue
            }

            paragraphBuf.add(line)
            i++
        }
        flushParagraph()
        return out
    }

    private fun splitTableRow(line: String): List<String> {
        val trimmed = line.trim().removePrefix("|").removeSuffix("|")
        return trimmed.split('|').map { it.trim() }
    }
}

internal fun buildInlineMarkdownString(
    text: String,
    linkColor: Color,
    codeBgColor: Color,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val len = text.length
    while (i < len) {
        // Inline code: `code`
        if (text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1) {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBgColor,
                        fontSize = 13.sp,
                    )
                ) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        // Markdown link: [label](url)
        if (text[i] == '[') {
            val closeBracket = text.indexOf(']', i + 1)
            if (closeBracket > i + 1 && closeBracket + 1 < len && text[closeBracket + 1] == '(') {
                val closeParen = text.indexOf(')', closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val label = text.substring(i + 1, closeBracket)
                    withStyle(
                        SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline,
                            fontWeight = FontWeight.Medium,
                        )
                    ) {
                        append(label)
                    }
                    i = closeParen + 1
                    continue
                }
            }
        }
        // Bold: **text** or __text__
        if (i + 1 < len && ((text[i] == '*' && text[i + 1] == '*') || (text[i] == '_' && text[i + 1] == '_'))) {
            val delim = text.substring(i, i + 2)
            val end = text.indexOf(delim, i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(buildInlineMarkdownString(text.substring(i + 2, end), linkColor, codeBgColor))
                }
                i = end + 2
                continue
            }
        }
        // Strikethrough: ~~text~~
        if (i + 1 < len && text[i] == '~' && text[i + 1] == '~') {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    append(text.substring(i + 2, end))
                }
                i = end + 2
                continue
            }
        }
        // Italic: *text* (avoid matching stray '*' surrounded by spaces)
        if (text[i] == '*' && i + 1 < len && !text[i + 1].isWhitespace()) {
            val end = text.indexOf('*', i + 1)
            if (end > i + 1 && !text[end - 1].isWhitespace()) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        append(text[i])
        i++
    }
}

/**
 * Renders formatted Markdown (headings, bold/italic/code spans, fenced code blocks with copy,
 * bullet/numbered lists, quotes, tables, dividers) and collapses harness-injected XML context
 * blocks into a clean disclosure card.
 */
@Composable
internal fun FormattedChatMarkdown(
    text: String,
    textColor: Color,
    isUserBubble: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(text) { ChatMarkdownParser.extractInjectedContext(text) }
    val blocks = remember(parsed.visibleText) { ChatMarkdownParser.parseBlocks(parsed.visibleText) }
    val linkColor = if (isUserBubble) textColor else MaterialTheme.colorScheme.primary
    val codeBgColor = if (isUserBubble) {
        textColor.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
    }
    val codeBlockSurface = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (parsed.injectedBlocks.isNotEmpty()) {
            var showInjected by remember(text) { mutableStateOf(false) }
            val tagSummary = parsed.injectedBlocks.map { it.tag }.distinct().joinToString(", ")
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showInjected = !showInjected },
            ) {
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Injected context ($tagSummary)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            imageVector = if (showInjected) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (showInjected) "Collapse injected context" else "Expand injected context",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (showInjected) {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                parsed.injectedBlocks.forEach { block ->
                                    Text(
                                        text = "<${block.tag}>\n${block.content}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (blocks.isEmpty() && parsed.visibleText.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = parsed.visibleText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = textColor,
                )
            }
        } else {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    blocks.forEach { block ->
                        when (block) {
                            is MarkdownBlock.Heading -> {
                                val style = when (block.level) {
                                    1 -> MaterialTheme.typography.titleMedium
                                    2 -> MaterialTheme.typography.titleSmall
                                    else -> MaterialTheme.typography.bodyLarge
                                }
                                Text(
                                    text = buildInlineMarkdownString(block.text, linkColor, codeBgColor),
                                    style = style,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textColor,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }

                            is MarkdownBlock.Paragraph -> {
                                Text(
                                    text = buildInlineMarkdownString(block.text, linkColor, codeBgColor),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = textColor,
                                )
                            }

                            is MarkdownBlock.BulletItem -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = block.marker,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = textColor.copy(alpha = 0.85f),
                                    )
                                    Text(
                                        text = buildInlineMarkdownString(block.text, linkColor, codeBgColor),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = textColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }

                            is MarkdownBlock.Quote -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min)
                                        .background(
                                            MaterialTheme.colorScheme.surface.copy(alpha = 0.35f),
                                            RoundedCornerShape(6.dp),
                                        )
                                        .padding(end = 8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(3.dp)
                                            .fillMaxHeight()
                                            .background(linkColor.copy(alpha = 0.7f)),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = buildInlineMarkdownString(block.text, linkColor, codeBgColor),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontStyle = FontStyle.Italic,
                                        color = textColor.copy(alpha = 0.9f),
                                        modifier = Modifier.padding(vertical = 6.dp),
                                    )
                                }
                            }

                            is MarkdownBlock.CodeBlock -> {
                                Surface(
                                    color = codeBlockSurface,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(
                                            width = 0.5.dp,
                                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                                            shape = RoundedCornerShape(8.dp),
                                        ),
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 10.dp, end = 4.dp, top = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = block.language.ifBlank { "code" },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            IconButton(
                                                onClick = { clipboard.setText(AnnotatedString(block.code)) },
                                                modifier = Modifier.size(28.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.ContentCopy,
                                                    contentDescription = "Copy code",
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                        }
                                        Text(
                                            text = block.code,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                                        )
                                    }
                                }
                            }

                            is MarkdownBlock.Table -> {
                                Surface(
                                    color = codeBlockSurface,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(
                                            width = 0.5.dp,
                                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                                            shape = RoundedCornerShape(8.dp),
                                        ),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .horizontalScroll(rememberScrollState())
                                            .padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            block.headers.forEach { header ->
                                                Text(
                                                    text = buildInlineMarkdownString(header, linkColor, codeBgColor),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    modifier = Modifier.width(120.dp),
                                                )
                                            }
                                        }
                                        HorizontalDivider()
                                        block.rows.forEach { row ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                                val cols = maxOf(block.headers.size, row.size)
                                                for (c in 0 until cols) {
                                                    Text(
                                                        text = buildInlineMarkdownString(row.getOrElse(c) { "" }, linkColor, codeBgColor),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.width(120.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            MarkdownBlock.Divider -> {
                                HorizontalDivider(
                                    color = textColor.copy(alpha = 0.25f),
                                    modifier = Modifier.padding(vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
