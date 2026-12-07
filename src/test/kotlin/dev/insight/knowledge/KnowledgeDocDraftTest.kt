package dev.insight.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KnowledgeDocDraftTest {
    private val known = setOf("c-1", "c-2")
    private val entries = setOf("src/app", "src/app/Main.kt")

    @Test fun `JSON paragraphs keep known ids from the list and from comments`() {
        val draft =
            parseDocDraft(
                """Sure: {"paragraphs":[{"text":"The app  starts here <!-- c-2 -->","claimIds":["c-1","c-1",{"n":3}]}]} done""",
                known,
                entries,
            )
        assertEquals(listOf(DocParagraph("The app starts here.", listOf("c-1", "c-2"))), draft.paragraphs)
        assertTrue(draft.warnings.isEmpty())
    }

    @Test fun `unknown ids and uncited paragraphs are dropped with warnings`() {
        val draft =
            parseDocDraft(
                """{"paragraphs":[{"text":"Cited.","claimIds":["c-1","c-9"]},{"text":"Uncited.","claimIds":["c-8"]},
                   {"text":"  ","claimIds":["c-1"]},{"claimIds":["c-1"]},"not an object",{"text":{"x":1},"claimIds":["c-2"]}]}""",
                known,
                entries,
            )
        assertEquals(listOf(DocParagraph("Cited.", listOf("c-1"))), draft.paragraphs)
        assertEquals(
            listOf(
                "Dropped citation of unknown claim id 'c-9'",
                "Dropped citation of unknown claim id 'c-8'",
                "Dropped a paragraph without valid citations",
            ),
            draft.warnings,
        )
    }

    @Test fun `entry point descriptions are kept only for candidates within the length limit`() {
        val long = "x".repeat(MAX_ENTRY_DESCRIPTION + 1)
        val draft =
            parseDocDraft(
                """{"paragraphs":[],"entryPoints":[
                  {"path":"/src/app/","description":"Wires the services. <!-- c-1 -->"},
                  {"path":"src/app/Main.kt","description":"$long"},
                  {"path":"src/other","description":"Not a candidate"},
                  {"path":"src/app/Main.kt","description":"  "},
                  {"description":"No path"},
                  7
                ]}""",
                known,
                entries,
            )
        assertEquals(mapOf("src/app" to "Wires the services"), draft.descriptions)
        assertTrue(draft.paragraphs.isEmpty())
    }

    @Test fun `prose replies are read paragraph by paragraph with comment citations`() {
        val reply =
            """
            # Heading

            The app starts in main. <!-- c-1, c-2 -->

            - a bullet <!-- c-1 -->

            * another <!-- c-1 -->

            Entry points for further exploration: <!-- c-1 -->

            No citation here
            """.trimIndent()
        val draft = parseDocDraft(reply, known, entries)
        assertEquals(listOf(DocParagraph("The app starts in main.", listOf("c-1", "c-2"))), draft.paragraphs)
        assertEquals(
            listOf(
                "Model reply was not JSON; read paragraphs and citation comments from the text",
                "Dropped a paragraph without valid citations",
            ),
            draft.warnings,
        )
        assertTrue(draft.descriptions.isEmpty())
    }

    @Test fun `JSON without paragraphs or broken JSON falls back to prose`() {
        listOf("""{"entryPoints":[]} <!-- c-1 -->""", """{"paragraphs": [ <!-- c-1 -->""", "} reversed { <!-- c-1 -->").forEach {
            val draft = parseDocDraft(it, known, entries)
            assertTrue(it, draft.warnings.first().startsWith("Model reply was not JSON"))
            assertEquals(it, listOf("c-1"), draft.paragraphs.single().claimIds)
        }
    }

    @Test fun `sentence punctuation and comment helpers`() {
        assertEquals("A b.", sentence(" A \n b "))
        assertEquals("Why?", sentence("Why?"))
        assertEquals("Yes!", sentence("Yes!"))
        assertEquals("", sentence("   "))
        assertEquals(listOf("a", "b", "c"), commentIds("x <!-- a,b; --> y <!--c-->"))
        assertEquals("x   y", stripComments("x <!-- a --> y"))
    }
}
