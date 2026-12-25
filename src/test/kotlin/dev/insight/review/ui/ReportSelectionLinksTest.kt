package dev.insight.review.ui

import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportSelectionLinksTest {
    @Test
    fun `selectionLinks preserves line numbers from following contextual or explicit links`() {
        val selected =
            selectionLinks(
                listOf(
                    ReportLink(0, "Widget.java", ReportTargetKind.FILE, candidates = listOf("src/demo/Widget.java"), lines = null),
                    ReportLink(
                        1,
                        "L50",
                        ReportTargetKind.FILE,
                        candidates = listOf("src/demo/Widget.java"),
                        lines = 50..50,
                        contextual = true,
                    ),
                    ReportLink(2, "Gadget.java:L12", ReportTargetKind.FILE, candidates = listOf("src/demo/Gadget.java"), lines = 12..12),
                    ReportLink(3, "Widget.java:L60", ReportTargetKind.FILE, candidates = listOf("src/demo/Widget.java"), lines = 60..60),
                ),
                absolutePath = { "/repo/$it" },
            )!!
        assertEquals(2, selected.files.size)
        assertEquals("src/demo/Widget.java", selected.files[0].path)
        assertEquals(50..50, selected.files[0].lines)
        assertEquals("src/demo/Gadget.java", selected.files[1].path)
        assertEquals(12..12, selected.files[1].lines)
    }
}
