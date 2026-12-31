package ai.kompile.chat.local.android.ui.components

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownParserTest {

    @Test
    fun extractsInjectedHarnessContextAndUnwrapsUserRequest() {
        val raw = """
            <USER_REQUEST>
            <memory_context>
            [Relevant incidents]
            {"id":"INC-1"}
            </memory_context>

            Fix the Android chat transcript rendering.

            <kompile_reminders>
            1. Plan before making changes.
            </kompile_reminders>
            </USER_REQUEST>
        """.trimIndent()

        val parsed = ChatMarkdownParser.extractInjectedContext(raw)
        assertEquals(listOf("memory_context", "kompile_reminders"), parsed.injectedBlocks.map { it.tag })
        assertEquals("Fix the Android chat transcript rendering.", parsed.visibleText)
    }

    @Test
    fun realJetBrainsGfmAstParsesHeadingsCodeFencesListsQuotesAndTables() {
        val md = """
            ## Summary
            Here is a **bold** note with `code` and [link](https://example.com).

            - First bullet
            1. Ordered item

            > Quoted insight

            ```kotlin
            fun greet() = println("hi")
            ```

            | Col A | Col B |
            | --- | --- |
            | 1 | 2 |
        """.trimIndent()

        val flavour = GFMFlavourDescriptor()
        val tree = MarkdownParser(flavour).buildMarkdownTreeFromString(md)
        val types = collectNodeTypes(tree)

        assertTrue(MarkdownElementTypes.ATX_2 in types)
        assertTrue(MarkdownElementTypes.STRONG in types)
        assertTrue(MarkdownElementTypes.CODE_SPAN in types)
        assertTrue(MarkdownElementTypes.INLINE_LINK in types)
        assertTrue(MarkdownElementTypes.UNORDERED_LIST in types)
        assertTrue(MarkdownElementTypes.ORDERED_LIST in types)
        assertTrue(MarkdownElementTypes.BLOCK_QUOTE in types)
        assertTrue(MarkdownElementTypes.CODE_FENCE in types)
        assertTrue(GFMElementTypes.TABLE in types)
    }

    private fun collectNodeTypes(node: ASTNode): Set<org.intellij.markdown.IElementType> {
        val out = mutableSetOf(node.type)
        for (child in node.children) {
            out.addAll(collectNodeTypes(child))
        }
        return out
    }
}
