package dev.insight.codereview

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSymbol
import dev.insight.review.RadarSymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeMatchFocusTest {
    private fun context(
        kind: ContextScopeKind,
        text: String = "",
        lines: IntRange? = null,
        path: String? = "src/A.kt",
        side: SourceSide = SourceSide.CURRENT,
        isPatch: Boolean = false,
        symbol: ContextSymbol? = null,
    ) = CodeContext(kind, "Label", path, path?.let { "/repo/$it" }, lines, side, text, isPatch, symbol)

    private fun heatFile(path: String) = HeatFile(path, "/repo/$path", "", emptyList())

    @Test
    fun `symbol becomes the reference with its name and kind`() {
        val symbol = ContextSymbol("render", "Ui.render", "function")
        val focus = codeMatchFocus(context(ContextScopeKind.SYMBOL, "fun render() {}", 4..6, symbol = symbol))!!
        assertEquals(CodeMatchFocus("src/A.kt", "/repo/src/A.kt", 4..6, reference = focus.reference), focus)
        val reference = focus.reference!!
        assertEquals("fun render() {}", reference.code)
        assertEquals("Ui.render", reference.label)
        assertEquals(RadarSymbolKind.FUNCTION, reference.kind)
        assertEquals(4..6, reference.lines)
    }

    @Test
    fun `line and selection use their text, files and directories only scroll`() {
        assertEquals("val x = 1", codeMatchFocus(context(ContextScopeKind.LINE, "val x = 1", 3..3))!!.reference!!.code)
        assertEquals("a\nb", codeMatchFocus(context(ContextScopeKind.SELECTION, "a\nb", 3..4))!!.reference!!.code)
        assertNull(codeMatchFocus(context(ContextScopeKind.SELECTION, "  \n", 3..4))!!.reference)
        assertNull(codeMatchFocus(context(ContextScopeKind.FILE, "whole file"))!!.reference)
        val directory = codeMatchFocus(context(ContextScopeKind.DIRECTORY, path = "src"))!!
        assertEquals(CodeMatchFocus("src", null, directory = true), directory)
    }

    @Test
    fun `patch selections keep the code of their side`() {
        val patch = "@@ -1,3 +1,3 @@\n keep\n-old\n+new\n tail"
        assertEquals("keep\nnew\ntail", patchSideCode(patch, SourceSide.AFTER))
        assertEquals("keep\nold\ntail", patchSideCode(patch, SourceSide.BEFORE))
        val focus = codeMatchFocus(context(ContextScopeKind.SELECTION, patch, 1..3, side = SourceSide.AFTER, isPatch = true))!!
        assertEquals("keep\nnew\ntail", focus.reference!!.code)
        val before = codeMatchFocus(context(ContextScopeKind.HUNK, patch, 1..3, side = SourceSide.BEFORE, isPatch = true))!!
        assertNull(before.lines)
        assertEquals("keep\nold\ntail", before.reference!!.code)
    }

    @Test
    fun `focus file is found by absolute path, path, or directory prefix`() {
        val files = listOf(heatFile("lib/B.kt"), heatFile("src/A.kt"), heatFile("src/sub/C.kt"))
        assertEquals("src/A.kt", codeMatchFocusFile(files, CodeMatchFocus("other", "/repo/src/A.kt"))!!.filePath)
        assertEquals("src/A.kt", codeMatchFocusFile(files, CodeMatchFocus("src/A.kt", null))!!.filePath)
        assertEquals("src/A.kt", codeMatchFocusFile(files, CodeMatchFocus("src", null, directory = true))!!.filePath)
        assertEquals("lib/B.kt", codeMatchFocusFile(files, CodeMatchFocus("", null, directory = true))!!.filePath)
        assertNull(codeMatchFocusFile(files, CodeMatchFocus("src/Missing.kt", "/repo/src/Missing.kt")))
    }
}
