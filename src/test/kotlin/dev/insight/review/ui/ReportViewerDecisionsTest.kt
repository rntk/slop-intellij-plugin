package dev.insight.review.ui

import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.copiedLinkPath
import dev.insight.linkedtext.copiedSymbolName
import dev.insight.links.SymbolMention
import dev.insight.model.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReportViewerDecisionsTest {
    private fun diff(
        path: String,
        absolutePath: String,
    ) = ReviewFile(path, absolutePath, null, "modified", "", path)

    private val app = diff("src/A.kt", "/repo/app/src/A.kt")
    private val lib = diff("lib/A.kt", "/repo/src/A.kt")

    @Test fun `a linked file opens the diff at its absolute path before one with the same relative path`() {
        assertEquals(lib, linkedDiffFile(listOf(app, lib), "src/A.kt", "/repo/src/A.kt"))
    }

    @Test fun `without a matching absolute path the relative path decides`() {
        assertEquals(app, linkedDiffFile(listOf(lib, app), "src/A.kt", "/elsewhere/A.kt"))
        assertEquals(app, linkedDiffFile(listOf(lib, app), "src/A.kt", null))
        assertNull(linkedDiffFile(listOf(app, lib), "src/B.kt", null))
    }

    @Test fun `copying a symbol takes its qualified name, else the linked text`() {
        val qualified = ReportLink(0, "run()", ReportTargetKind.SYMBOL, symbol = SymbolMention(0, 5, "run", listOf("a", "Task")))

        assertEquals("a.Task.run", copiedSymbolName(qualified))
        assertEquals("run()", copiedSymbolName(ReportLink(0, "run()", ReportTargetKind.SYMBOL)))
    }

    @Test fun `copying a path keeps a file's lines and marks a directory`() {
        val file = ReportLink(0, "A", ReportTargetKind.FILE, listOf("src/A.kt"), 3..5)

        assertEquals("src/A.kt:L3-L5", copiedLinkPath(file))
        assertEquals("src/main/", copiedLinkPath(ReportLink(0, "main", ReportTargetKind.DIRECTORY, listOf("src/main"))))
        assertNull(copiedLinkPath(ReportLink(0, "gone", ReportTargetKind.FILE)))
    }

    @Test fun `loaded text is rendered again only for the report it was read from and while no rendering runs`() {
        val shown = ReportSource.PastedText("one", "text")
        val previous = ReportSource.PastedText("one", "text")

        assertEquals("text", rerenderableText(shown, "text", shown, rendering = false))
        assertNull(rerenderableText(shown, "text", shown, rendering = true))
        assertNull(rerenderableText(shown, "text", previous, rendering = false))
        assertNull(rerenderableText(shown, null, shown, rendering = false))
        assertNull(rerenderableText(null, "text", null, rendering = false))
    }
}
