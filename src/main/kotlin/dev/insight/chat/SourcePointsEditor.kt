package dev.insight.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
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
import dev.insight.ui.ColumnSource
import dev.insight.ui.SourceColumnStrip
import dev.insight.ui.SourceColumnViewer
import dev.insight.ui.firstFocus
import dev.insight.ui.firstItem
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.io.IOException
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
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
    private val scope = uiCoroutineScope(project)
    private val panes = mutableListOf<Column>()
    private val strip = SourceColumnStrip { panes.map { it.viewer } }
    private val scroll = strip.scroll

    /** The latest location was added but not scrolled to yet. */
    private var revealing = false
    private val changed: () -> Unit = { refresh() }

    init {
        scroll.firstFocus { focusColumn()?.viewer?.editor?.contentComponent }
        file.source.listeners += changed
        scroll.viewport.addChangeListener { strip.updateVisible() }
        refresh()
    }

    private fun refresh() {
        if (strip.disposed) return
        file.source.points.drop(panes.size).forEach { view ->
            val pane = Column(view)
            panes += pane
            strip.columns.add(pane)
        }
        strip.columns.revalidate()
        strip.columns.repaint()
        revealing = panes.isNotEmpty()
        strip.updateVisible()
        SwingUtilities.invokeLater {
            if (!strip.disposed && panes.isNotEmpty()) {
                strip.scrollTo(panes.lastIndex)
                revealing = false
                strip.updateVisible()
            }
        }
    }

    /**
     * The loaded column showing the most, the latest of equals; never a neighbor loaded outside the viewport. The latest
     * location counts as shown while the scroll to it is pending.
     */
    private fun focusColumn(): Column? {
        if (revealing) return panes.lastOrNull()?.takeIf { it.viewer.editor != null }
        return panes.indices
            .reversed()
            .filter { panes[it].viewer.editor != null && strip.shownWidth(it) > 0 }
            .maxByOrNull(strip::shownWidth)
            ?.let(panes::get)
    }

    private inner class Column(
        view: SourcePointView,
    ) : JPanel(BorderLayout()) {
        val viewer = PointViewer(view)

        init {
            strip.fit(this, 500)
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
            add(viewer, BorderLayout.CENTER)
        }
    }

    private inner class PointViewer(
        private val view: SourcePointView,
    ) : SourceColumnViewer(project, scope, strip.focusHost) {
        override fun immediate(): ColumnSource? = if (view.content.spilled) null else text(view.content.text)

        override suspend fun read(): ColumnSource =
            try {
                text(withContext(Dispatchers.IO) { view.content.text })
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (!project.isDisposed) logger<SourcePointsEditor>().warn("Could not read the captured source", e)
                UNAVAILABLE
            } catch (e: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                if (!project.isDisposed) throw e
                UNAVAILABLE
            }

        private fun text(content: String) =
            ColumnSource.Text(
                EditorFactory.getInstance().createDocument(content),
                { EditorHighlighterFactory.getInstance().createEditorHighlighter(project, view.point.path) },
                { TextRange(targetOffset(it), it.getLineEndOffset(view.point.endLine - 1)) },
            )

        override fun configure(viewer: EditorEx) {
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
            viewer.settings.isFoldingOutlineShown = false
        }

        override fun targetOffset(document: Document): Int = document.getLineStartOffset(view.point.line - 1)
    }

    override fun getComponent(): JComponent = scroll

    override fun getPreferredFocusedComponent(): JComponent = scroll.firstItem() ?: scroll

    override fun getName() = "Source Locations"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified() = false

    override fun isValid() = !strip.disposed && !file.source.disposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        scope.cancel()
        file.source.listeners -= changed
        strip.dispose()
    }

    private companion object {
        val UNAVAILABLE = ColumnSource.Unavailable("Captured source unavailable")
    }
}
