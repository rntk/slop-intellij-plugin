package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomChatPromptTest {
    private val patch = "@@ -1,3 +1,4 @@ fun parse\n a\n-b\n+c\n+d\n e\n@@ -20,2 +21,2 @@ fun close\n-y\n+z\n"
    private val file = ReviewFile("src/Parser.kt", "/repo/src/Parser.kt", null, "modified", patch, "a1")
    private val units = diffAtoms(listOf(file)).map { AtomUnit.of(listOf(it)) }
    private val parse = units.first { it.rows.first == 1 }
    private val summary =
        Summary(
            listOf(
                SummarySegment("Replaces b with c and d. ", listOf(SummarySource.Rows(3, 5))),
                SummarySegment("This keeps parsing lenient.", emptyList()),
            ),
        )

    private fun prompt(
        focus: AtomChatFocus,
        chars: Int = ATOM_CHAT_PINNED_CHARS,
    ) = atomChatPrompt(focus, ReviewDialect.DIFF, mapOf(file.path to file), "main..topic", chars)

    @Test
    fun `a sentence chat pins the sentence, the rows it cites and its atom`() {
        val text = prompt(AtomChatFocus.Sentence(parse, 0, summary))
        assertTrue(text.contains("level: sentence"))
        assertTrue(text.contains("comparison: main..topic"))
        assertTrue(text.contains("The summary sentence the question is about (generated, not proof):\nReplaces b with c and d."))
        assertTrue(text.contains("Code the sentence cites, with patch line numbers before \"|\":\n3|-b\n4|+c\n5|+d\n"))
        assertTrue(text.contains("The atom's other summary sentences:\n- This keeps parsing lenient."))
        assertTrue(text.contains("1|@@ -1,3 +1,4 @@ fun parse"))
        // The diff wall's tool policy applies.
        assertTrue(text.contains("search_diff"))
    }

    @Test
    fun `a file chat pins its atom outline and diff, and says where to read on when cut`() {
        val entries = units.map { AtomEntry(it, if (it == parse) summary else null) }
        val whole = prompt(AtomChatFocus.File(file.path, entries, "Parser changes."))
        assertTrue(whole.contains("Generated summary of this file (model interpretation, not proof):\nParser changes."))
        assertTrue(whole.contains("(not summarized yet)"))
        assertTrue(whole.contains("9|+z"))
        assertFalse(whole.contains("It continues"))
        val cut = prompt(AtomChatFocus.File(file.path, entries, null), chars = 40)
        assertTrue(cut.contains("read_diff_files (path ${file.path}, offset"))
        assertFalse(cut.contains("9|+z"))
    }

    @Test
    fun `a file chat keeps the numbered blank row at the budget boundary`() {
        val source = CodeFile("src/A.kt", "/repo/src/A.kt", "first\n\nthird\n")
        val text =
            atomChatPrompt(
                AtomChatFocus.File(source.path, emptyList(), null),
                ReviewDialect.CODE,
                mapOf(source.path to source),
                "src",
                pinnedChars = 7,
            )

        assertTrue(text.contains("1|first\n2|\n[It continues at line 3 of 3;"))
        assertFalse(text.contains("3|third"))
    }

    @Test
    fun `a review chat lists its files and pins code until the budget runs out`() {
        val other = ReviewFile("src/Writer.kt", "/repo/src/Writer.kt", null, "modified", "@@ -5 +5 @@\n-old\n+new\n", "b1")
        val focus = AtomChatFocus.Review(null, listOf(file.path, other.path), mapOf(file.path to units.map { AtomEntry(it, summary) }))
        val text = atomChatPrompt(focus, ReviewDialect.DIFF, mapOf(file.path to file, other.path to other), "", 200)
        assertTrue(text.contains("Files (2):\n- src/Parser.kt\n- src/Writer.kt"))
        assertTrue(text.contains("Atoms of src/Parser.kt"))
        assertTrue(text.contains("not pinned for size"))
    }

    @Test
    fun `a code review chat numbers file lines and uses the code tools`() {
        val source = CodeFile("src/A.kt", "/repo/src/A.kt", "class A {\n    fun a() = 1\n}\n")
        val atom = ReviewAtom("src/A.kt#A.a:2", source.path, AtomKind.DECLARATION, "A.a", 2..2, "    fun a() = 1")
        val text =
            atomChatPrompt(
                AtomChatFocus.Block(AtomUnit.of(listOf(atom)), null),
                ReviewDialect.CODE,
                mapOf(source.path to source),
                "src",
            )
        assertTrue(text.contains("review scope: src"))
        assertTrue(text.contains("2|    fun a() = 1"))
        assertTrue(text.contains("read_code (path src/A.kt, start_line 1)"))
        assertTrue(text.contains("search_code"))
    }

    @Test
    fun `chat keys follow content, so a changed sentence or atom starts a fresh chat`() {
        val sentence = AtomChatFocus.Sentence(parse, 0, summary)
        assertEquals(sentence.key, AtomChatFocus.Sentence(parse, 0, summary).key)
        val rewritten = Summary(listOf(SummarySegment("Swaps b for c and d.", summary.segments[0].sources)) + summary.segments.drop(1))
        assertNotEquals(sentence.key, AtomChatFocus.Sentence(parse, 0, rewritten).key)
        assertNotEquals(sentence.key, AtomChatFocus.Sentence(parse, 1, summary).key)
        assertNotEquals(AtomChatFocus.Block(parse, summary).key, AtomChatFocus.Block(units.last(), summary).key)
        assertEquals("file:${file.path}", AtomChatFocus.File(file.path, emptyList(), null).key)
    }
}
