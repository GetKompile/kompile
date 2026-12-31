package ai.kompile.chat.local.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeFence
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.SyntaxThemes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor

data class InjectedContextBlock(
    val tag: String,
    val content: String,
)

data class ParsedChatTurnText(
    val injectedBlocks: List<InjectedContextBlock>,
    val visibleText: String,
)

/**
 * Separates harness-injected XML metadata envelopes (such as {@code <memory_context>} and
 * {@code <kompile_reminders>}) from the visible Markdown body so transcripts can collapse
 * injected context cleanly before handing the body to the real CommonMark/GFM renderer.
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
}

/**
 * Renders chat bubbles and peer transcripts with the real JetBrains CommonMark/GFM Markdown AST
 * ({@code com.mikepenz:multiplatform-markdown-renderer-m3}) plus syntax-highlighted fenced code
 * blocks ({@code dev.snipme:highlights}), while collapsing harness-injected XML context envelopes.
 */
@Composable
internal fun FormattedChatMarkdown(
    text: String,
    textColor: Color,
    isUserBubble: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(text) { ChatMarkdownParser.extractInjectedContext(text) }
    val isDarkTheme = isSystemInDarkTheme()
    val highlightsBuilder = remember(isDarkTheme) {
        Highlights.Builder().theme(SyntaxThemes.atom(darkMode = isDarkTheme))
    }
    val gfmFlavour = remember { GFMFlavourDescriptor() }

    val linkColor = if (isUserBubble) textColor else MaterialTheme.colorScheme.primary
    val codeBg = if (isUserBubble) {
        textColor.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.80f)
    }
    val inlineCodeBg = if (isUserBubble) {
        textColor.copy(alpha = 0.16f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
    }
    val codeTextColor = if (isUserBubble) textColor else MaterialTheme.colorScheme.onSurface

    val colors = markdownColor(
        text = textColor,
        codeText = codeTextColor,
        inlineCodeText = codeTextColor,
        linkText = linkColor,
        codeBackground = codeBg,
        inlineCodeBackground = inlineCodeBg,
        dividerColor = textColor.copy(alpha = 0.25f),
        tableText = textColor,
        tableBackground = codeBg.copy(alpha = 0.55f),
    )

    val bodyStyle = MaterialTheme.typography.bodyMedium
    val typography = markdownTypography(
        h1 = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
        h2 = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
        h3 = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        h4 = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
        h5 = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
        h6 = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        text = bodyStyle,
        code = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        inlineCode = bodyStyle.copy(fontFamily = FontFamily.Monospace),
        quote = bodyStyle.plus(SpanStyle(fontStyle = FontStyle.Italic)),
        paragraph = bodyStyle,
        ordered = bodyStyle,
        bullet = bodyStyle,
        list = bodyStyle,
        link = bodyStyle.copy(
            fontWeight = FontWeight.Medium,
            textDecoration = TextDecoration.Underline,
        ),
    )

    val components = remember(highlightsBuilder) {
        markdownComponents(
            codeBlock = { MarkdownHighlightedCodeBlock(it.content, it.node, highlightsBuilder) },
            codeFence = { MarkdownHighlightedCodeFence(it.content, it.node, highlightsBuilder) },
        )
    }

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

        if (parsed.visibleText.isNotEmpty()) {
            SelectionContainer {
                Markdown(
                    content = parsed.visibleText,
                    colors = colors,
                    typography = typography,
                    flavour = gfmFlavour,
                    components = components,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
