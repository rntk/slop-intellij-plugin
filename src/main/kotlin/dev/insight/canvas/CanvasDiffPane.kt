package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import dev.insight.InsightBundle
import dev.insight.context.installContextKeys
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseWheelEvent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

/**
 * A native read-only viewer of a file's changed hunks, [rows], highlighted like [path]'s file type. Added and removed lines
 * are tinted as in the IDE's diff; the gutter numbers new-side lines, leaving removed lines unnumbered.
 */
internal class CanvasDiffPane(
    project: Project,
    path: String,
    val rows: List<CanvasDiffRow>,
    /** Offers the Context picker at [at] for the 1-based new-side file line, null when the diff has none. */
    private val openContext: (line: Int?, at: RelativePoint) -> Unit = { _, _ -> },
    private val searchSelection: ((String, RelativePoint) -> Unit)? = null,
    wheel: (MouseWheelEvent) -> Unit,
) : JPanel(BorderLayout()),
    Disposable {
    val editor =
        EditorFactory.getInstance().createViewer(
            EditorFactory.getInstance().createDocument(rows.joinToString("\n") { it.text }),
            project,
        ) as EditorEx
    private val baseFontSize = editor.colorsScheme.editorFontSize2D

    /** The widest the pane grows before its lines scroll sideways, in pixels. */
    var maxWidth = Int.MAX_VALUE

    /** The tallest the pane grows, in pixels; longer diffs scroll vertically inside the pane. */
    var maxHeight = Int.MAX_VALUE
        set(value) {
            field = value
            capCanvasViewerHeight(editor, value)
        }

    init {
        editor.highlighter =
            EditorHighlighterFactory.getInstance().createEditorHighlighter(
                project,
                FileTypeManager.getInstance().getFileTypeByFileName(path.substringAfterLast('/')),
            )
        configureCanvasViewer(editor, wheel)
        editor.gutter.setLineNumberConverter(
            object : LineNumberConverter {
                override fun convert(
                    editor: Editor,
                    lineNumber: Int,
                ): Int? = rows.getOrNull(lineNumber - 1)?.new

                override fun getMaxLineNumber(editor: Editor): Int = rows.maxOfOrNull { it.new ?: 0 } ?: 0
            },
        )
        val scheme = editor.colorsScheme
        rows.forEachIndexed { line, row ->
            val background =
                when (row.kind) {
                    CanvasDiffRow.Kind.ADDED -> scheme.getAttributes(DiffColors.DIFF_INSERTED)?.backgroundColor ?: ADDED
                    CanvasDiffRow.Kind.REMOVED -> scheme.getAttributes(DiffColors.DIFF_DELETED)?.backgroundColor ?: REMOVED
                    CanvasDiffRow.Kind.GAP -> GAP
                    CanvasDiffRow.Kind.CONTEXT -> null
                } ?: return@forEachIndexed
            editor.markupModel.addLineHighlighter(
                line,
                HighlighterLayer.SELECTION - 2,
                TextAttributes().apply { backgroundColor = background },
            )
        }
        editor.installPopupHandler { event ->
            val row = event.logicalPosition.line
            showContextMenu(row, RelativePoint(event.mouseEvent))
            true
        }
        installContextKeys(
            editor.contentComponent,
            focusedBounds = { caretBounds() },
            showMenu = { at -> showContextMenu(editor.caretModel.logicalPosition.line, at) },
            showPicker = { at -> openContext(canvasDiffRowLine(rows, editor.caretModel.logicalPosition.line), at) },
        )
        add(editor.component, BorderLayout.CENTER)
    }

    private fun caretBounds(): Rectangle? =
        editor.visualPositionToXY(editor.caretModel.visualPosition).let { Rectangle(it.x, it.y, 0, editor.lineHeight) }

    private fun showContextMenu(
        row: Int,
        at: RelativePoint,
    ) = contextMenu(row, at).show(at.component, at.point.x, at.point.y)

    /** The menu of row [row], whose actions anchor their popups at [at]. */
    internal fun contextMenu(
        row: Int,
        at: RelativePoint,
    ): JPopupMenu {
        val line = canvasDiffRowLine(rows, row)
        val selected = editor.selectionModel.selectedText
        val menu = JPopupMenu()
        menu.add(
            JMenuItem(InsightBundle.message("canvas.context.open")).apply {
                name = "canvas-diff-action:Context"
                isEnabled = line != null
                addActionListener { openContext(line, at) }
            },
        )
        menu.add(
            JMenuItem("Copy").apply {
                name = "canvas-diff-action:Copy"
                isEnabled = selected != null
                addActionListener { selected?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) } }
            },
        )
        if (!selected.isNullOrBlank() && searchSelection != null) {
            menu.add(
                JMenuItem(InsightBundle.message("canvas.selection.search")).apply {
                    addActionListener { searchSelection.invoke(selected, at) }
                },
            )
        }
        return menu
    }

    /** The zoom the editor's font was last sized for; re-fonting relays out the whole editor, so an unchanged zoom is skipped. */
    private var fontZoom = Double.NaN

    fun applyZoom(zoom: Double) {
        if (zoom == fontZoom) return
        fontZoom = zoom
        editor.setFontSize((baseFontSize * zoom).toFloat())
        revalidate()
    }

    override fun getPreferredSize(): Dimension = canvasViewerSize(editor, width, maxWidth, maxHeight)

    override fun dispose() {
        if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
    }

    private companion object {
        val ADDED = JBColor(0xDDF5E3, 0x2D4535)
        val REMOVED = JBColor(0xF9DEDE, 0x4D3134)
        val GAP = JBColor(0xEEF2F8, 0x2E3239)
    }
}
