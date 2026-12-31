package ai.kompile.chat.local.android.ui.components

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
    fun parsesHeadingsCodeBlocksListsQuotesTablesAndDividers() {
        val md = """
            ## Summary
            Here is a **bold** note with `code` and [link](file:///tmp/a.kt).

            - First bullet
            1. Ordered item

            > Quoted insight

            ```kotlin
            fun greet() = println("hi")
            ```

            | Col A | Col B |
            | --- | --- |
            | 1 | 2 |

            ---
        """.trimIndent()

        val blocks = ChatMarkdownParser.parseBlocks(md)
        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertEquals(2, (blocks[0] as MarkdownBlock.Heading).level)
        assertTrue(blocks[1] is MarkdownBlock.Paragraph)
        assertTrue(blocks[2] is MarkdownBlock.BulletItem)
        assertEquals("•", (blocks[2] as MarkdownBlock.BulletItem).marker)
        assertTrue(blocks[3] is MarkdownBlock.BulletItem)
        assertEquals("1.", (blocks[3] as MarkdownBlock.BulletItem).marker)
        assertTrue(blocks[4] is MarkdownBlock.Quote)
        assertTrue(blocks[5] is MarkdownBlock.CodeBlock)
        assertEquals("kotlin", (blocks[5] as MarkdownBlock.CodeBlock).language)
        assertTrue((blocks[5] as MarkdownBlock.CodeBlock).code.contains("println"))
        assertTrue(blocks[6] is MarkdownBlock.Table)
        assertEquals(listOf("Col A", "Col B"), (blocks[6] as MarkdownBlock.Table).headers)
        assertEquals(listOf(listOf("1", "2")), (blocks[6] as MarkdownBlock.Table).rows)
        assertTrue(blocks[7] is MarkdownBlock.Divider)
    }
}
