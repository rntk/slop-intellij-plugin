package dev.insight.context

import dev.insight.agent.SourceSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextExportTest {
    private fun scope(
        kind: ContextScopeKind,
        label: String,
        path: String?,
        text: String,
        lines: IntRange? = null,
        side: SourceSide = SourceSide.CURRENT,
        patch: Boolean = false,
        files: List<String> = listOfNotNull(path),
    ) = CodeContext(kind, label, path, null, lines, side, text, patch, files = files)

    private val file = scope(ContextScopeKind.FILE, "File A.kt", "src/A.kt", "class A\n")
    private val symbol = scope(ContextScopeKind.SYMBOL, "Class A", "src/A.kt", "class A", 1..1)
    private val fileSummary = scope(ContextScopeKind.SUMMARY, "Summary of A.kt", "src/A.kt", "Holds A.")
    private val otherSummary = scope(ContextScopeKind.SUMMARY, "Summary of B.kt", "src/B.kt", "Holds B.")
    private val change =
        scope(ContextScopeKind.CHANGE, "Change (2 files)", null, "patch", patch = true, files = listOf("src/A.kt", "src/B.kt"))
    private val changeSummary =
        scope(ContextScopeKind.SUMMARY, "Change summary", null, "Adds A and B.", files = listOf("src/B.kt", "src/A.kt"))

    @Test
    fun aSinglePartIsItsMarkdownBlock() {
        assertEquals(symbol.toMarkdown(), ContextExport(symbol, listOf(symbol)).toMarkdown())
    }

    @Test
    fun summariesComeBeforeTheCodeUnderATitle() {
        val markdown = ContextExport(file, listOf(file), listOf(fileSummary)).toMarkdown()
        assertTrue(markdown, markdown.startsWith("# File A.kt `src/A.kt`\n\n**Summary of A.kt**"))
        assertTrue(markdown.indexOf("Holds A.") < markdown.indexOf("class A"))
    }

    @Test
    fun partsPastTheLimitAreLeftOutWithANote() {
        val big = file.copy(text = "x".repeat(200))
        val markdown = ContextExport(change, listOf(big, big.copy(path = "src/B.kt"))).toMarkdown(limit = 300)
        assertEquals(1, Regex("x{200}").findAll(markdown).count())
        assertTrue(markdown, markdown.contains("> Note: 1 more part left out"))
    }

    @Test
    fun aSingleHugePartIsCut() {
        val big = file.copy(text = "line\n".repeat(100))
        val markdown = ContextExport(big, listOf(big)).toMarkdown(limit = 50)
        assertTrue(markdown, markdown.contains("(truncated: "))
    }

    @Test
    fun notesFollowTheParts() {
        val markdown = ContextExport(change, listOf(file), notes = listOf("Could not read src/B.kt.")).toMarkdown()
        assertTrue(markdown, markdown.endsWith("> Note: Could not read src/B.kt.\n"))
    }

    @Test
    fun relatedSummariesMatchTheSameFileOrTheSameFiles() {
        val candidates = listOf(symbol, file, fileSummary, otherSummary, change, changeSummary)
        assertEquals(listOf(fileSummary), relatedSummaries(symbol, candidates))
        assertEquals(listOf(fileSummary), relatedSummaries(file, candidates))
        assertEquals(listOf(changeSummary), relatedSummaries(change, candidates))
        assertEquals(emptyList<CodeContext>(), relatedSummaries(fileSummary, candidates))
    }

    @Test
    fun referencesListLocationsAndLinkedLines() {
        assertEquals("src/A.kt:1", ContextExport(symbol, listOf(symbol)).toReferences())
        val removed = symbol.copy(side = SourceSide.BEFORE, lines = 3..5)
        assertEquals("src/A.kt:3-5 (removed)", ContextExport(removed, listOf(removed)).toReferences())
        assertEquals("src/A.kt\nsrc/B.kt", ContextExport(change, listOf(change)).toReferences())
        val links = change.copy(isPatch = false)
        assertEquals(
            "src/A.kt:3\nsrc/B.kt",
            ContextExport(links, listOf(links)).toReferences(listOf(LinkedFile("src/A.kt", null, 3..3))),
        )
        val directory = scope(ContextScopeKind.DIRECTORY, "Directory src", "src", "", files = emptyList())
        assertEquals("src/", ContextExport(directory, listOf(directory)).toReferences())
        assertEquals("src/A.kt", ContextExport(directory, listOf(file)).toReferences())
        assertFalse(hasReferences(scope(ContextScopeKind.SELECTION, "Selected text", null, "text")))
    }

    @Test
    fun cappedTextIsRecognized() {
        assertTrue(isCappedText(capContext("a\n".repeat(100), 20)))
        assertTrue(isCappedText("--- a ---\nx\n… (preview truncated)\n"))
        assertFalse(isCappedText("a\nb\n"))
    }

    @Test
    fun slicesAndFileNames() {
        assertEquals("b\nc", sliceLines("a\r\nb\r\nc\r\nd\r\n", 2..3))
        assertEquals("d", sliceLines("a\nb\nc\nd", 4..9))
        assertEquals("function-render.md", suggestedContextFileName(symbol.copy(label = "Function render")))
        assertEquals("hunk-10-4-10-6.md", suggestedContextFileName(symbol.copy(label = "Hunk @@ -10,4 +10,6 @@")))
    }
}
