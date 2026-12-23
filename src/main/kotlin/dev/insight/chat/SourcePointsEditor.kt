package dev.insight.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.insight.agent.CapturedText
import dev.insight.agent.CapturedTextPool
import dev.insight.agent.SourcePoint
import dev.insight.agent.ToolInputException
import dev.insight.codereview.projectTextSpill
import dev.insight.context.ContextData
import dev.insight.core.openInEditor
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.ui.firstFocus
import dev.insight.ui.firstItem
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.runOnEdtWithWriteIntent
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Rectangle
import java.beans.PropertyChangeListener
import java.io.IOException
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingUtilities

internal data class SourcePointView(
    val point: SourcePoint,
    val content: CapturedText,
    val pickerContext: ((String) -> ContextData)? = null,
)

/** Validate before opening the UI, and keep a private document of the exact inspected source. */
private fun sourcePointView(
    point: SourcePoint,
    source: String,
    texts: CapturedTextPool,
): SourcePointView {
    val text = StringUtil.convertLineSeparators(source)
    val count = text.count { it == '\n' } + 1
    if (point.line < 1 || point.endLine < point.line || point.line > count) {
        throw ToolInputException("${point.path} has $count lines; use a range within the file.")
    }
    return SourcePointView(point.copy(endLine = minOf(point.endLine, count)), texts.share(text))
}

/** One conversation's source locations. All access is on the EDT; closing the view retains its locations. */
internal class SourcePoints(
    private val project: Project,
    title: String,
) : Disposable {
    val file = SourcePointsFile(this, title)
    val points = mutableListOf<SourcePointView>()
    private var texts = CapturedTextPool(projectTextSpill(project))
    val listeners = mutableListOf<() -> Unit>()
    var disposed = false
        private set

    suspend fun show(
        point: SourcePoint,
        source: () -> String,
        validate: () -> Unit = {},
        pickerContext: ((String) -> ContextData)? = null,
    ): String =
        withContext(Dispatchers.EDT) {
            if (disposed || project.isDisposed) throw ToolInputException("This conversation is closed")
            validate()
            val pool = texts
            val view =
                withContext(Dispatchers.IO) {
                    sourcePointView(point, source(), pool).copy(pickerContext = pickerContext)
                }
            if (disposed || project.isDisposed || pool !== texts) throw ToolInputException("This conversation changed")
            validate()
            points += view
            listeners.toList().forEach { it() }
            file.openInEditor(project, focus = false)
            val shown = view.point
            "Showing ${shown.path}:${shown.line}" +
                (if (shown.endLine == shown.line) "" else "-${shown.endLine}") +
                (shown.side?.let { " (${it.label})" } ?: "") + " in side-by-side column ${points.size}."
        }

    fun clear() {
        if (!project.isDisposed) {
            project.getServiceIfCreated(FileEditorManager::class.java)?.closeFile(file)
        }
        points.clear()
        // A capture still running after clear can only write into its old pool.
        texts = CapturedTextPool(projectTextSpill(project))
    }

    override fun dispose() {
        disposed = true
        clear()
        listeners.clear()
    }
}

class SourcePointsFile internal constructor(
    internal val source: SourcePoints,
    title: String,
) : LightVirtualFile("Source: $title") {
    init {
        isWritable = false
        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    }
}

class SourcePointsEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is SourcePointsFile && !file.source.disposed

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = SourcePointsEditor(project, file as SourcePointsFile)

    override fun getEditorTypeId() = "insight-source-points"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

internal class SourcePointsEditor(
    private val project: Project,
    private val file: SourcePointsFile,
) : UserDataHolderBase(),
    FileEditor {
    private val columnWidth = JBUI.scale(520)
    private val columns =
        object : JPanel(), Scrollable {
            override fun getPreferredScrollableViewportSize() = preferredSize

            override fun getScrollableUnitIncrement(
                rect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = JBUI.scale(40)

            override fun getScrollableBlockIncrement(
                rect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = columnWidth

            override fun getScrollableTracksViewportWidth() = false

            override fun getScrollableTracksViewportHeight() = true
        }.apply { layout = BoxLayout(this, BoxLayout.X_AXIS) }
    private val scroll = JBScrollPane(columns)
    private val scope = uiCoroutineScope(project)
    private val panes = mutableListOf<Column>()
    private var disposed = false

    /** The latest location was added but not scrolled to yet. */
    private var revealing = false
    private val changed: () -> Unit = { refresh() }

    init {
        scroll.firstFocus { focusColumn()?.editor?.contentComponent }
        file.source.listeners += changed
        scroll.viewport.addChangeListener { updateVisible() }
        refresh()
    }

    private fun refresh() {
        if (disposed) return
        file.source.points.drop(panes.size).forEach { view ->
            val pane = Column(view)
            panes += pane
            columns.add(pane)
        }
        columns.revalidate()
        columns.repaint()
        revealing = panes.isNotEmpty()
        updateVisible()
        SwingUtilities.invokeLater {
            if (!disposed && panes.isNotEmpty()) {
                columns.scrollRectToVisible(Rectangle((panes.size - 1) * columnWidth, 0, columnWidth, 1))
                revealing = false
                updateVisible()
            }
        }
    }

    /**
     * The loaded column showing the most, the latest of equals; never a neighbor loaded outside the viewport. The latest
     * location counts as shown while the scroll to it is pending.
     */
    private fun focusColumn(): Column? {
        if (revealing) return panes.lastOrNull()?.takeIf { it.editor != null }
        val left = scroll.viewport.viewPosition.x
        val right = left + maxOf(scroll.viewport.width, columnWidth)

        fun shownWidth(index: Int) = minOf((index + 1) * columnWidth, right) - maxOf(index * columnWidth, left)
        return panes.indices
            .reversed()
            .filter { panes[it].editor != null && shownWidth(it) > 0 }
            .maxByOrNull(::shownWidth)
            ?.let(panes::get)
    }

    /** Bound native editor resources to the visible columns and one neighbor on either side. */
    private fun updateVisible() = keepFocusWithin(scroll) { loadVisible() }

    private fun loadVisible() {
        if (disposed) return
        val left = scroll.viewport.viewPosition.x
        val right = left + maxOf(scroll.viewport.width, columnWidth)
        runOnEdtWithWriteIntent {
            panes.forEachIndexed { index, pane ->
                if ((index + 1) * columnWidth >= left - columnWidth &&
                    index * columnWidth <= right + columnWidth
                ) {
                    pane.load()
                } else {
                    pane.release()
                }
            }
        }
    }

    private inner class Column(
        val view: SourcePointView,
    ) : JPanel(BorderLayout()) {
        var editor: EditorEx? = null
        private val body = JPanel(BorderLayout())
        private var loadJob: Job? = null
        private var verticalOffset: Int? = null
        private var horizontalOffset = 0

        init {
            preferredSize = Dimension(columnWidth, JBUI.scale(500))
            minimumSize = Dimension(columnWidth, 0)
            maximumSize = Dimension(columnWidth, Int.MAX_VALUE)
            border = JBUI.Borders.empty(6)
            val point = view.point
            val range = if (point.endLine == point.line) "${point.line}" else "${point.line}-${point.endLine}"
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    add(
                        JLabel("${point.path}:$range${point.side?.let { " (${it.label})" } ?: ""}").apply {
                            toolTipText = text
                        },
                        BorderLayout.NORTH,
                    )
                    point.comment?.let { comment ->
                        add(
                            JBScrollPane(
                                JBTextArea(comment, 3, 40).apply {
                                    isEditable = false
                                    lineWrap = true
                                    wrapStyleWord = true
                                    caretPosition = 0
                                },
                            ),
                            BorderLayout.CENTER,
                        )
                    }
                },
                BorderLayout.NORTH,
            )
            add(body, BorderLayout.CENTER)
        }

        fun load() {
            if (editor != null || loadJob != null || project.isDisposed) return
            if (!view.content.spilled) {
                open(view.content.text)
                return
            }
            body.add(JLabel("Loading source…"), BorderLayout.CENTER)
            body.revalidate()
            body.repaint()
            loadJob =
                scope.launch(ModalityState.current().asContextElement()) {
                    val text =
                        try {
                            withContext(Dispatchers.IO) { view.content.text }
                        } catch (e: IOException) {
                            if (!disposed && !project.isDisposed) {
                                logger<SourcePointsEditor>().warn("Could not read the captured source", e)
                                body.removeAll()
                                body.add(JLabel("Captured source unavailable"), BorderLayout.CENTER)
                                body.revalidate()
                                body.repaint()
                            }
                            return@launch
                        } catch (e: IllegalStateException) {
                            ensureActive()
                            if (project.isDisposed) return@launch
                            throw e
                        }
                    if (!disposed && !project.isDisposed) keepFocusWithin(scroll) { open(text) }
                }
        }

        private fun open(text: String) {
            val factory = EditorFactory.getInstance()
            val viewer = factory.createViewer(factory.createDocument(text), project) as EditorEx
            editor = viewer
            view.pickerContext?.let { context ->
                ReviewCodeNavigation.useContext(viewer.contentComponent) { context(viewer.document.text) }
            }
            ReviewCodeNavigation.install(viewer, project) { line, column ->
                ReviewCodeLocation(
                    view.point.path,
                    viewer.document.text,
                    line + 1,
                    column,
                    side = view.point.side ?: dev.insight.agent.SourceSide.CURRENT,
                )
            }
            viewer.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, view.point.path)
            viewer.settings.apply {
                isLineNumbersShown = true
                isFoldingOutlineShown = false
                isUseSoftWraps = false
            }
            val start = viewer.document.getLineStartOffset(view.point.line - 1)
            val end = viewer.document.getLineEndOffset(view.point.endLine - 1)
            viewer.markupModel.addRangeHighlighter(
                start,
                end,
                HighlighterLayer.SELECTION - 1,
                TextAttributes().apply { backgroundColor = JBColor(Color(235, 240, 255), Color(47, 57, 77)) },
                HighlighterTargetArea.LINES_IN_RANGE,
            )
            viewer.caretModel.moveToOffset(start)
            body.removeAll()
            body.add(viewer.component, BorderLayout.CENTER)
            body.revalidate()
            body.repaint()
            ApplicationManager.getApplication().invokeLater({
                if (!disposed && editor === viewer) {
                    viewer.scrollingModel.disableAnimation()
                    val saved = verticalOffset
                    if (saved == null) {
                        viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
                    } else {
                        viewer.scrollingModel.scrollVertically(saved)
                    }
                    viewer.scrollingModel.scrollHorizontally(horizontalOffset)
                }
            }, ModalityState.any())
        }

        fun release() {
            if (editor == null && loadJob == null) return
            loadJob?.cancel()
            loadJob = null
            editor?.let { viewer ->
                verticalOffset = viewer.scrollingModel.verticalScrollOffset
                horizontalOffset = viewer.scrollingModel.horizontalScrollOffset
                editor = null
                EditorFactory.getInstance().releaseEditor(viewer)
            }
            body.removeAll()
            body.revalidate()
            body.repaint()
        }
    }

    override fun getComponent(): JComponent = scroll

    override fun getPreferredFocusedComponent(): JComponent = scroll.firstItem() ?: scroll

    override fun getName() = "Source Locations"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified() = false

    override fun isValid() = !disposed && !file.source.disposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        disposed = true
        scope.cancel()
        file.source.listeners -= changed
        runOnEdtWithWriteIntent { panes.forEach { it.release() } }
    }
}
