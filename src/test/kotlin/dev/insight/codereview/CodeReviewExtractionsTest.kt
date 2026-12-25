package dev.insight.codereview

import dev.insight.diff.DeclarationMetrics
import dev.insight.diff.Metric
import dev.insight.graph.SymbolKind
import dev.insight.model.CodeScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeReviewExtractionsTest {
    private val scope = CodeScope("src/app", "/repo/src/app/")

    @Test fun `review folder path is relative to the scope folder`() {
        assertEquals("src/app", reviewFolderPath(scope, "ignored", "/repo/src/app"))
        assertEquals("src/app/ui/list", reviewFolderPath(scope, "ignored", "/repo/src/app/ui/list/"))
        assertEquals("ui", reviewFolderPath(CodeScope("", "/repo"), "ignored", "/repo/ui"))
    }

    @Test fun `review folder path rejects folders outside the scope`() {
        assertNull(reviewFolderPath(scope, "src/appendix", "/repo/src/appendix"))
        assertNull(reviewFolderPath(scope, "src", "/repo/src"))
    }

    @Test fun `review folder path without an absolute path uses the named path`() {
        assertEquals("src/app/ui", reviewFolderPath(scope, "src/app/ui", null))
        assertNull(reviewFolderPath(scope, "", null))
    }

    @Test fun `folder and extension need a name with an extension`() {
        assertEquals("src/app" to "kt", folderAndExtension("src/app/A.kt"))
        assertEquals("" to "gz", folderAndExtension("data.tar.gz"))
        assertNull(folderAndExtension("src/Makefile"))
        assertNull(folderAndExtension("src/.gitignore"))
        assertNull(folderAndExtension("src/trailing."))
    }

    @Test fun `function tooltip escapes names and lists the other metrics`() {
        val decl =
            DeclarationMetrics(
                "src/A<B>.kt",
                "Box<T>.get",
                SymbolKind.FUNCTION,
                7,
                null,
                mapOf(Metric.CODE_LINES to 12, Metric.CYCLOMATIC to 3),
            )

        assertEquals(
            "<html><b>Box&lt;T&gt;.get</b><br>src/A&lt;B&gt;.kt:7<br>${Metric.CYCLOMATIC.label}: <b>3</b>" +
                "<br>${Metric.CODE_LINES.label}: 12<br>Click to open</html>",
            functionTooltip(decl, Metric.CYCLOMATIC),
        )
    }

    @Test fun `function tooltip without values shows zero and no extras`() {
        val decl = DeclarationMetrics("A.kt", "f", SymbolKind.FUNCTION, 1, null, null)

        assertEquals(
            "<html><b>f</b><br>A.kt:1<br>${Metric.COGNITIVE.label}: <b>0</b><br>Click to open</html>",
            functionTooltip(decl, Metric.COGNITIVE),
        )
    }

    @Test fun `text is cut with an ellipsis only when it does not fit`() {
        assertEquals("abcd", ellipsized("abcd", 4) { it.length })
        assertEquals("ab…", ellipsized("abcd", 3) { it.length })
        assertEquals("…", ellipsized("abcd", 0) { it.length })
    }

    @Test fun `heatmap export summary counts blocks and distinct files`() {
        fun entry(
            path: String,
            line: Int,
        ) = HeatExportEntry(HeatBlock(path, "/repo/$path", "f", null, line..line, "f()"), 0.5)

        assertEquals("1 block in 1 file", heatmapExportSummary(listOf(entry("a.kt", 1))))
        assertEquals("3 blocks in 2 files", heatmapExportSummary(listOf(entry("a.kt", 1), entry("a.kt", 2), entry("b.kt", 1))))
        assertEquals("0 blocks in 0 files", heatmapExportSummary(emptyList()))
    }
}
