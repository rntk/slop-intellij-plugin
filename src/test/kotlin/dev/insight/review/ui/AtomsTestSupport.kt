package dev.insight.review.ui

import com.intellij.openapi.Disposable
import dev.insight.model.ReviewFile
import java.awt.Dimension
import javax.swing.JPanel

/** Two hunks of `src/Parser.kt`: rows 1 to 6 and 7 to 9. */
internal val PARSER_PATCH =
    listOf(
        "@@ -1,3 +1,4 @@ fun parse",
        " a",
        "-b",
        "+c",
        "+d",
        " e",
        "@@ -20,2 +21,2 @@ fun close",
        "-y",
        "+z",
    ).joinToString("\n", postfix = "\n")

internal const val WRITER_PATCH = "@@ -5,1 +5,1 @@ fun write\n-old\n+new\n"

internal val parserFile = ReviewFile("src/Parser.kt", "/repo/src/Parser.kt", null, "modified", PARSER_PATCH, "a1")
internal val writerFile = ReviewFile("src/Writer.kt", "/repo/src/Writer.kt", null, "modified", WRITER_PATCH, "b1")

internal fun AtomsPanel.wall(path: String): AtomWallBody? =
    (0 until sectionCount).firstOrNull { sectionPath(it) == path }?.let { sectionView(it) as? AtomWallBody }

/** Stands in for the IDE's viewer of a whole file. */
internal class FakeViewer :
    JPanel(),
    Disposable {
    var disposed = false

    init {
        preferredSize = Dimension(300, 5000)
    }

    override fun dispose() {
        disposed = true
    }
}
