package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.TextAnnotationGutterProvider
import com.intellij.openapi.editor.colors.ColorKey
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.safety.SafetyEvidence
import dev.insight.ui.accessibleAs
import dev.insight.ui.keepFocusWithin
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Why a row is marked. [gutter] says it in words next to the row, so the colour is never the only sign. */
internal enum class SafetyRowMark(
    val label: String,
    private val tint: Color,
    val gutter: String?,
) {
    CITED("Cited", Color(0xE8A800), null),
    SENT("Sent", Color(0x3FA654), null),
    PARTLY("Partly sent", Color(0xE8A800), "partly"),
    NOT_SENT("Never sent", Color(0xE0454A), "not sent"),
    ;

    /** Mixed into the background of the editor rather than of the IDE, whose theme can be light while the editor is dark. */
    fun background(scheme: EditorColorsScheme): Color = ColorUtil.mix(scheme.defaultBackground, tint, 0.25)
}

/** Text for [SafetyEvidenceView]. */
internal class SafetySourceText(
    val path: String,
    val text: String,
    val isPatch: Boolean,
    /** The file line of each row, 0 for none; null numbers the rows themselves. */
    val rowLines: IntArray? = null,
    /** What the rows are of; null for a text that is not in the review, which then offers no navigation. */
    private val evidence: SafetyEvidence? = null,
) {
    /** The code at a 0-based [row] and [column]. */
    fun locationAt(
        row: Int,
        column: Int,
    ): ReviewCodeLocation? = evidence?.let { safetyCodeLocation(it, row + 1, column) }

    fun sameAs(other: SafetySourceText?): Boolean =
        other != null &&
            path == other.path &&
            isPatch == other.isPatch &&
            text == other.text &&
            evidence?.file?.fingerprint == other.evidence?.file?.fingerprint &&
            rowLines.contentEquals(other.rowLines)

    companion object {
        /** Maps every row of a patch to its line, so call it off the EDT. */
        fun of(evidence: SafetyEvidence) =
            SafetySourceText(evidence.file.path, evidence.text, evidence.isPatch, safetyRowLines(evidence), evidence)
    }
}

/** A read-only editor over the source or patch of one file with marked rows. It stays while the same text is shown. EDT. */
internal class SafetyEvidenceView(
    private val project: Project,
    private val accessibleName: String,
    /** Takes the focus when the editor that had it is replaced. */
    private val focusFallback: JComponent,
) : Disposable {
    var editor: EditorEx? = null
        private set
    private var shown: SafetySourceText? = null
    private val highlighters = mutableListOf<RangeHighlighter>()
    private var marks: Map<SafetyRowMark, List<IntRange>> = emptyMap()
    private val messageText = plainText("safety-source-message").apply { foreground = UIUtil.getContextHelpForeground() }
    private val messagePanel =
        JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(12)
            add(messageText, BorderLayout.NORTH)
        }

    val component: JPanel = JPanel(BorderLayout())

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            EditorColorsManager.TOPIC,
            EditorColorsListener {
                val current = editor ?: return@EditorColorsListener
                val shownMarks = marks
                clearMarks(current)
                mark(current, shownMarks)
            },
        )
    }

    /** Shows [text] instead of a source. */
    fun message(text: String) {
        messageText.text = text
        if (messagePanel.parent === component) return
        keepFocusWithin(component, focusFallback) {
            release()
            replaceContent(messagePanel)
        }
    }

    /** Shows [source] with [marked] rows, 1-based, and brings [scrollTo] into view when it is given. */
    fun show(
        source: SafetySourceText,
        marked: Map<SafetyRowMark, List<IntRange>>,
        scrollTo: Int? = null,
    ) {
        val current = editor?.takeIf { source.sameAs(shown) } ?: create(source)
        mark(current, marked)
        if (scrollTo != null) scroll(current, scrollTo)
    }

    private fun create(source: SafetySourceText): EditorEx =
        keepFocusWithin(component, focusFallback) {
            release()
            val factory = EditorFactory.getInstance()
            val created = factory.createViewer(factory.createDocument(source.text), project) as EditorEx
            val fileName = if (source.isPatch) "${source.path}.patch" else source.path
            created.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, fileName)
            created.settings.apply {
                isLineNumbersShown = true
                isFoldingOutlineShown = false
                isLineMarkerAreaShown = false
                isUseSoftWraps = false
                additionalLinesCount = 0
                additionalColumnsCount = 0
            }
            source.rowLines?.let { lines ->
                created.gutter.setLineNumberConverter(
                    object : LineNumberConverter {
                        override fun convert(
                            editor: Editor,
                            lineNumber: Int,
                        ): Int? = lines.getOrNull(lineNumber - 1)?.takeIf { it > 0 }

                        override fun getMaxLineNumber(editor: Editor): Int = lines.maxOrNull() ?: 0
                    },
                )
            }
            created.contentComponent.accessibleAs(accessibleName)
            ReviewCodeNavigation.install(created, project, source::locationAt)
            editor = created
            shown = source
            replaceContent(created.component)
            created
        }

    private fun mark(
        editor: EditorEx,
        marked: Map<SafetyRowMark, List<IntRange>>,
    ) {
        if (marks == marked) return
        clearMarks(editor)
        marks = marked
        val document = editor.document
        val gutter = arrayOfNulls<SafetyRowMark>(document.lineCount)
        for ((mark, ranges) in marked) {
            for (range in ranges) {
                val first = range.first - 1
                val last = minOf(range.last, document.lineCount) - 1
                if (first < 0 || first > last) continue
                if (mark.gutter != null) for (line in first..last) gutter[line] = mark
                highlighters +=
                    editor.markupModel.addRangeHighlighter(
                        document.getLineStartOffset(first),
                        document.getLineEndOffset(last),
                        HighlighterLayer.SELECTION - 1,
                        TextAttributes().apply { backgroundColor = mark.background(editor.colorsScheme) },
                        HighlighterTargetArea.LINES_IN_RANGE,
                    )
            }
        }
        if (gutter.any { it != null }) editor.gutter.registerTextAnnotation(MarkGutter(gutter))
    }

    private fun clearMarks(editor: EditorEx) {
        highlighters.forEach { if (it.isValid) it.dispose() }
        highlighters.clear()
        editor.gutter.closeAllAnnotations()
        marks = emptyMap()
    }

    private fun scroll(
        editor: EditorEx,
        row: Int,
    ) {
        if (editor.document.lineCount == 0) return
        editor.caretModel.moveToOffset(editor.document.getLineStartOffset((row - 1).coerceIn(0, editor.document.lineCount - 1)))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        // A new editor has no size until it is laid out, so the scroll above may do nothing.
        SwingUtilities.invokeLater {
            if (editor.isDisposed || this.editor !== editor) return@invokeLater
            editor.scrollingModel.disableAnimation()
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            editor.scrollingModel.enableAnimation()
        }
    }

    /** The rows marked as [mark]. */
    fun marked(mark: SafetyRowMark): List<IntRange> = marks[mark].orEmpty()

    private fun replaceContent(content: JComponent) {
        component.removeAll()
        component.add(content, BorderLayout.CENTER)
        component.revalidate()
        component.repaint()
    }

    private fun release() {
        val old = editor ?: return
        clearMarks(old)
        editor = null
        shown = null
        if (!old.isDisposed) EditorFactory.getInstance().releaseEditor(old)
    }

    override fun dispose() = release()

    private class MarkGutter(
        private val rows: Array<SafetyRowMark?>,
    ) : TextAnnotationGutterProvider {
        override fun getLineText(
            line: Int,
            editor: Editor,
        ): String? = rows.getOrNull(line)?.gutter

        override fun getToolTip(
            line: Int,
            editor: Editor,
        ): String? = rows.getOrNull(line)?.label

        override fun getStyle(
            line: Int,
            editor: Editor,
        ): EditorFontType = EditorFontType.PLAIN

        override fun getColor(
            line: Int,
            editor: Editor,
        ): ColorKey = EditorColors.ANNOTATIONS_COLOR

        override fun getBgColor(
            line: Int,
            editor: Editor,
        ): Color? = rows.getOrNull(line)?.background(editor.colorsScheme)

        override fun getPopupActions(
            line: Int,
            editor: Editor,
        ): List<AnAction> = emptyList()

        override fun gutterClosed() = Unit
    }
}
