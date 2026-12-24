package dev.insight.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighter
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.Scrollable

/** Whether the column at [index] is within one column's width of the viewport [left]..[right] and should hold its editor. */
internal fun columnNearViewport(
    index: Int,
    columnWidth: Int,
    left: Int,
    right: Int,
) = (index + 1) * columnWidth >= left - columnWidth && index * columnWidth <= right + columnWidth

/**
 * A horizontally scrolling row of equally wide source columns. Only the columns in the viewport and one neighbor on either
 * side own a native editor, however many there are. [viewers] lists the columns' viewers in order; focus lost to a released
 * editor stays within [focusHost], by default the [scroll] pane. EDT only.
 */
internal class SourceColumnStrip(
    focusHost: JComponent? = null,
    private val viewers: () -> List<SourceColumnViewer>,
) {
    val columnWidth = JBUI.scale(520)
    val columns: JPanel =
        object : JPanel(), Scrollable {
            override fun getPreferredScrollableViewportSize() = preferredSize

            override fun getScrollableUnitIncrement(
                visibleRect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = JBUI.scale(40)

            override fun getScrollableBlockIncrement(
                visibleRect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = columnWidth

            override fun getScrollableTracksViewportWidth() = false

            override fun getScrollableTracksViewportHeight() = true
        }.apply { layout = BoxLayout(this, BoxLayout.X_AXIS) }
    val scroll = JBScrollPane(columns)
    val focusHost: JComponent = focusHost ?: scroll
    var disposed = false
        private set

    /** Gives [column] the strip's width and lets it fill the strip's height. */
    fun fit(
        column: JComponent,
        preferredHeight: Int,
    ) {
        column.preferredSize = Dimension(columnWidth, JBUI.scale(preferredHeight))
        column.minimumSize = Dimension(columnWidth, 0)
        column.maximumSize = Dimension(columnWidth, Int.MAX_VALUE)
    }

    fun scrollTo(index: Int) = columns.scrollRectToVisible(Rectangle(index * columnWidth, 0, columnWidth, 1))

    /** How much of the column at [index] is in the viewport; not positive when it is outside. */
    fun shownWidth(index: Int): Int {
        val left = scroll.viewport.viewPosition.x
        return minOf((index + 1) * columnWidth, rightOf(left)) - maxOf(index * columnWidth, left)
    }

    /** Loads the columns near a viewport starting at [left] and releases the rest. */
    fun updateVisible(left: Int = scroll.viewport.viewPosition.x) {
        if (disposed) return
        val right = rightOf(left)
        keepFocusWithin(focusHost) {
            runOnEdtWithWriteIntent {
                viewers().forEachIndexed { index, viewer ->
                    if (columnNearViewport(index, columnWidth, left, right)) viewer.load() else viewer.release()
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        runOnEdtWithWriteIntent { viewers().forEach { it.release() } }
    }

    private fun rightOf(left: Int) = left + maxOf(scroll.viewport.width, columnWidth)
}

/** What a column shows once its source is read. */
internal sealed interface ColumnSource {
    /** [range] is highlighted by lines and the caret starts at its start; null leaves an empty document unmarked. */
    class Text(
        val document: Document,
        val highlighter: () -> EditorHighlighter,
        val range: (Document) -> TextRange?,
    ) : ColumnSource

    /** Why there is no source. */
    class Unavailable(
        val message: String,
    ) : ColumnSource
}

/**
 * The read-only editor of one column of a [SourceColumnStrip]. It exists only between [load] and [release]; a column loaded
 * again returns to where it was scrolled, unless [goToTarget] asked for its target since. Loads run in [scope], which its
 * owner cancels on disposal. EDT only.
 */
internal abstract class SourceColumnViewer(
    private val project: Project,
    private val scope: CoroutineScope,
    private val focusHost: JComponent,
    private val idleText: String? = null,
) : JPanel(BorderLayout()) {
    var editor: EditorEx? = null
        private set
    private var loaded = false
    private var loadJob: Job? = null
    private var targetRequested = false
    private var verticalOffset: Int? = null
    private var horizontalOffset = 0

    init {
        idleText?.let { add(JLabel(it)) }
    }

    /** The source when it is at hand without blocking the EDT; null to [read] it. */
    protected abstract fun immediate(): ColumnSource?

    /** Reads the source. Called on the EDT, so it must move blocking work off it. */
    protected abstract suspend fun read(): ColumnSource

    /** Sets up a new [viewer] before it is shown. */
    protected abstract fun configure(viewer: EditorEx)

    /** The offset [goToTarget] moves to; null when it is gone. */
    protected abstract fun targetOffset(document: Document): Int?

    fun load() {
        if (loaded || project.isDisposed) return
        loaded = true
        targetRequested = false
        val ready = immediate()
        if (ready != null) {
            attach(ready)
            return
        }
        showOnly(JLabel("Loading source…"))
        loadJob =
            scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                val source = read()
                // A release cancels this job, so it can only be the load the column still waits for.
                if (!project.isDisposed) runOnEdtWithWriteIntent { keepFocusWithin(focusHost) { attach(source) } }
            }
    }

    fun release() {
        if (!loaded) return
        loaded = false
        loadJob?.cancel()
        loadJob = null
        editor?.let { viewer ->
            verticalOffset = viewer.scrollingModel.verticalScrollOffset
            horizontalOffset = viewer.scrollingModel.horizontalScrollOffset
            editor = null
            EditorFactory.getInstance().releaseEditor(viewer)
        }
        showOnly(idleText?.let(::JLabel))
    }

    /** Moves the caret to the column's target and scrolls to it, now or once the column has loaded. */
    fun goToTarget() {
        targetRequested = true
        val viewer = editor ?: return
        val offset = targetOffset(viewer.document) ?: return
        viewer.caretModel.moveToOffset(offset.coerceIn(0, viewer.document.textLength))
        viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    private fun attach(source: ColumnSource) {
        when (source) {
            is ColumnSource.Unavailable -> showOnly(JLabel(source.message))
            is ColumnSource.Text -> showOnly(open(source).component)
        }
    }

    private fun open(source: ColumnSource.Text): EditorEx {
        val document = source.document
        val viewer = EditorFactory.getInstance().createViewer(document, project) as EditorEx
        editor = viewer
        viewer.highlighter = source.highlighter()
        viewer.settings.apply {
            isLineNumbersShown = true
            isUseSoftWraps = false
        }
        configure(viewer)
        source.range(document)?.let { range ->
            val start = range.startOffset.coerceIn(0, document.textLength)
            viewer.markupModel.addRangeHighlighter(
                start,
                range.endOffset.coerceIn(start, document.textLength),
                HighlighterLayer.SELECTION - 1,
                TextAttributes().apply { backgroundColor = JBColor(Color(235, 240, 255), Color(47, 57, 77)) },
                HighlighterTargetArea.LINES_IN_RANGE,
            )
            viewer.caretModel.moveToOffset(start)
        }
        // Scrolling needs the layout of the shown editor.
        ApplicationManager.getApplication().invokeLater({ if (editor === viewer) scrollAfterLayout(viewer) }, ModalityState.any())
        return viewer
    }

    private fun scrollAfterLayout(viewer: EditorEx) {
        viewer.scrollingModel.disableAnimation()
        if (targetRequested) {
            // Navigation can arrive after loading but before this layout callback.
            goToTarget()
            return
        }
        verticalOffset?.let(viewer.scrollingModel::scrollVertically) ?: viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
        viewer.scrollingModel.scrollHorizontally(horizontalOffset)
    }

    private fun showOnly(content: JComponent?) {
        removeAll()
        content?.let { add(it, BorderLayout.CENTER) }
        revalidate()
        repaint()
    }
}
