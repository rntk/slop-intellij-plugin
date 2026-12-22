package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBUI
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSourceBlock
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JPanel
import kotlin.math.roundToInt

/** A private snapshot document: native selection, highlighting and scrolling, with no writes to project files. */
internal class DiffSourceEditor(
    val block: ReviewSourceBlock,
    project: Project?,
) : JPanel(BorderLayout()),
    Disposable {
    internal val editor =
        EditorFactory.getInstance().createViewer(
            EditorFactory.getInstance().createDocument(block.text),
            project,
        ) as EditorEx
    private val baseFontSize = editor.colorsScheme.editorFontSize

    init {
        editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, block.range.path)
        editor.settings.apply {
            isLineNumbersShown = true
            isFoldingOutlineShown = false
            isLineMarkerAreaShown = false
            isUseSoftWraps = false
            additionalLinesCount = 0
            additionalColumnsCount = 0
        }
        editor.gutter.setLineNumberConverter(
            object : LineNumberConverter {
                override fun convert(
                    editor: Editor,
                    lineNumber: Int,
                ): Int = block.range.startLine + lineNumber - 1

                override fun getMaxLineNumber(editor: Editor): Int = block.range.endLine
            },
        )
        add(editor.component, BorderLayout.CENTER)
        ReviewCodeNavigation.install(editor, project, ::locationAt)
    }

    /** Runs in popup and key handlers, so the full text is left for background work to read. */
    internal fun locationAt(
        line: Int,
        column: Int,
    ): ReviewCodeLocation? {
        if (line !in 0 until editor.document.lineCount) return null
        return ReviewCodeLocation(
            block.sourcePath,
            block.fullText ?: return null,
            block.range.startLine + line,
            column,
            block.absolutePath,
            block.range.side,
            reviewFile = block.reviewFile,
        )
    }

    /** Scales only the editor's text, for hosts that size the component themselves, such as the summary tree. */
    fun zoomText(zoom: Double) {
        val size = (baseFontSize * zoom).toFloat()
        if (editor.colorsScheme.editorFontSize2D != size) editor.setFontSize(size)
    }

    fun resizeFor(
        width: Int,
        zoom: Double,
    ) {
        zoomText(zoom)
        val lines = block.range.endLine - block.range.startLine + 1
        preferredSize = Dimension(width, minOf(editor.lineHeight * lines + JBUI.scale(24), (JBUI.scale(400) * zoom).roundToInt()))
    }

    override fun dispose() {
        if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
    }
}
