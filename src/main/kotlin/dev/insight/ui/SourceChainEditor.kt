package dev.insight.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.insight.core.ProjectPaths
import dev.insight.core.openInEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Rectangle
import java.beans.PropertyChangeListener
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable

/** One visit in a reading chain. Lines are 0-based and inclusive; repeated files remain separate visits. */
internal data class SourceChainLocation(
    val path: String,
    val title: String,
    val line: Int,
    val endLine: Int = line,
    val file: VirtualFile? = null,
    val summary: String? = null,
)

internal class SourceChainFile(
    val locations: List<SourceChainLocation>,
    title: String,
) : LightVirtualFile("Side by side: $title") {
    init {
        isWritable = false
        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    }
}

internal fun openSourceChain(
    project: Project,
    locations: List<SourceChainLocation>,
    title: String,
) {
    if (locations.isNotEmpty()) SourceChainFile(locations, title).openInEditor(project)
}

class SourceChainEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is SourceChainFile

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = SourceChainEditor(project, file as SourceChainFile)

    override fun getEditorTypeId() = "insight-source-chain"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Full current source documents, positioned at each step of a chain without requiring an application graph. */
private class SourceChainEditor(
    private val project: Project,
    private val file: SourceChainFile,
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
    private val panes = file.locations.mapIndexed { index, location -> Column(index, location) }
    private val choice = ComboBox(file.locations.mapIndexed { index, location -> "${index + 1}. ${location.title}" }.toTypedArray())
    private val panel =
        JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT)).apply {
                    add(JLabel("Go to step:"))
                    add(choice)
                    add(JButton("Previous").apply { addActionListener { move(-1) } })
                    add(JButton("Next").apply { addActionListener { move(1) } })
                },
                BorderLayout.NORTH,
            )
            add(scroll, BorderLayout.CENTER)
        }
    private var disposed = false
    private val scope = uiCoroutineScope(project)

    init {
        panel.firstFocus { panes.getOrNull(choice.selectedIndex)?.sourceFocus() }
        panes.forEach(columns::add)
        choice.addActionListener { reveal(choice.selectedIndex) }
        scroll.viewport.addChangeListener { updateVisible() }
        updateVisible()
    }

    private fun move(delta: Int) {
        if (panes.isNotEmpty()) choice.selectedIndex = (choice.selectedIndex + delta).coerceIn(panes.indices)
    }

    private fun reveal(index: Int) {
        if (disposed || index !in panes.indices) return
        scroll.viewport.viewSize = columns.preferredSize
        columns.scrollRectToVisible(Rectangle(index * columnWidth, 0, columnWidth, 1))
        updateVisible()
        panes[index].focusLocation()
    }

    /** Bound native editor resources even for long chains. Each visit keeps its own scroll position. */
    private fun updateVisible() = keepFocusWithin(panel) { loadVisible() }

    private fun loadVisible() {
        if (disposed) return
        val left = scroll.viewport.viewPosition.x
        val right = left + maxOf(scroll.viewport.width, columnWidth)
        runOnEdtWithWriteIntent {
            panes.forEachIndexed { index, pane ->
                if ((index + 1) * columnWidth >= left - columnWidth && index * columnWidth <= right + columnWidth) {
                    pane.load()
                } else {
                    pane.release()
                }
            }
        }
    }

    private fun cachedFile(location: SourceChainLocation): VirtualFile? = location.file?.takeIf { it.isValid && !it.isDirectory }

    private suspend fun resolveAsync(location: SourceChainLocation): VirtualFile? =
        cachedFile(location)
            ?: location.path.takeIf { it.isNotBlank() }?.let { path ->
                withContext(Dispatchers.IO) {
                    readAction {
                        ProjectPaths.findRelativeOrAbsolute(project, path)?.takeUnless { it.isDirectory }
                    }
                }
            }

    private inner class Column(
        index: Int,
        private val step: SourceChainLocation,
    ) : JPanel(BorderLayout(0, JBUI.scale(4))) {
        private val body = JPanel(BorderLayout())
        private var editor: Editor? = null
        private var loaded = false
        private var loadJob: Job? = null
        private var verticalOffset: Int? = null
        private var horizontalOffset = 0
        private var focusRequested = false

        init {
            preferredSize = Dimension(columnWidth, JBUI.scale(600))
            minimumSize = Dimension(columnWidth, 0)
            maximumSize = Dimension(columnWidth, Int.MAX_VALUE)
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border()), JBUI.Borders.empty(6))
            val heading =
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    add(JLabel("${index + 1}. ${step.title}"), BorderLayout.NORTH)
                    add(JLabel("${step.path}:${step.line + 1}").apply { toolTipText = text }, BorderLayout.CENTER)
                    add(
                        ActionLink("Source") {
                            val immediate = cachedFile(step)
                            if (immediate != null) {
                                OpenFileDescriptor(project, immediate, maxOf(0, step.line), 0).navigate(true)
                            } else {
                                scope.launch(ModalityState.any().asContextElement()) {
                                    val target = resolveAsync(step)
                                    if (!disposed && !project.isDisposed && target != null) {
                                        OpenFileDescriptor(project, target, maxOf(0, step.line), 0).navigate(true)
                                    }
                                }
                            }
                        },
                        BorderLayout.SOUTH,
                    )
                }
            add(
                JPanel(BorderLayout(0, JBUI.scale(6))).apply {
                    add(heading, BorderLayout.NORTH)
                    step.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                        add(
                            JBScrollPane(
                                JBTextArea(summary, 4, 0).apply {
                                    name = "source-chain-summary"
                                    isEditable = false
                                    lineWrap = true
                                    wrapStyleWord = true
                                    font =
                                        com.intellij.util.ui.UIUtil
                                            .getLabelFont()
                                    caretPosition = 0
                                },
                                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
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
            if (loaded) return
            loaded = true
            focusRequested = false
            val immediateFile = cachedFile(step)
            val cachedDocument = immediateFile?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
            if (immediateFile != null && cachedDocument != null) {
                attachDocument(immediateFile, cachedDocument)
                return
            }
            if (immediateFile == null && step.path.isBlank()) {
                attachDocument(null, null)
                return
            }
            body.removeAll()
            body.add(JLabel("Loading source…"))
            body.revalidate()
            body.repaint()
            loadJob?.cancel()
            loadJob =
                scope.launch(ModalityState.any().asContextElement()) {
                    val target = immediateFile ?: resolveAsync(step)
                    val document =
                        target?.let { vf ->
                            withContext(Dispatchers.IO) {
                                readAction {
                                    if (!vf.isValid ||
                                        vf.isDirectory
                                    ) {
                                        null
                                    } else {
                                        FileDocumentManager.getInstance().getDocument(vf)
                                    }
                                }
                            }
                        }
                    if (!disposed && loaded && !project.isDisposed) {
                        runOnEdtWithWriteIntent {
                            if (!disposed && loaded && !project.isDisposed && editor == null) {
                                keepFocusWithin(panel) { attachDocument(target, document) }
                            }
                        }
                    }
                }
        }

        private fun attachDocument(
            target: VirtualFile?,
            document: Document?,
        ) {
            body.removeAll()
            if (target == null || document == null) {
                body.add(JLabel("Source is no longer available."))
            } else {
                val viewer = EditorFactory.getInstance().createViewer(document, project) as EditorEx
                editor = viewer
                viewer.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, target)
                viewer.settings.apply {
                    isLineNumbersShown = true
                    isFoldingOutlineShown = true
                    isAutoCodeFoldingEnabled = false
                    isUseSoftWraps = false
                }
                if (document.lineCount > 0) {
                    val first = step.line.coerceIn(0, document.lineCount - 1)
                    val last = step.endLine.coerceIn(first, document.lineCount - 1)
                    viewer.markupModel.addRangeHighlighter(
                        document.getLineStartOffset(first),
                        document.getLineEndOffset(last),
                        HighlighterLayer.SELECTION - 1,
                        TextAttributes().apply { backgroundColor = JBColor(Color(235, 240, 255), Color(47, 57, 77)) },
                        HighlighterTargetArea.LINES_IN_RANGE,
                    )
                    viewer.caretModel.moveToOffset(document.getLineStartOffset(first))
                }
                body.add(viewer.component, BorderLayout.CENTER)
                ApplicationManager.getApplication().invokeLater({
                    if (!disposed && editor === viewer) {
                        viewer.scrollingModel.disableAnimation()
                        if (focusRequested) {
                            // Navigation can arrive after loading but before this layout callback.
                            focusLocation()
                        } else {
                            verticalOffset?.let(viewer.scrollingModel::scrollVertically)
                                ?: viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
                            viewer.scrollingModel.scrollHorizontally(horizontalOffset)
                        }
                    }
                }, ModalityState.any())
            }
            body.revalidate()
            body.repaint()
        }

        fun sourceFocus(): JComponent? = editor?.contentComponent

        fun focusLocation() {
            focusRequested = true
            val viewer = editor ?: return
            val lineCount = viewer.document.lineCount
            if (lineCount == 0) {
                viewer.caretModel.moveToOffset(0)
            } else {
                viewer.caretModel.moveToLogicalPosition(LogicalPosition(step.line.coerceIn(0, lineCount - 1), 0))
            }
            viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
        }

        fun release() {
            loadJob?.cancel()
            loadJob = null
            editor?.let { viewer ->
                verticalOffset = viewer.scrollingModel.verticalScrollOffset
                horizontalOffset = viewer.scrollingModel.horizontalScrollOffset
                editor = null
                EditorFactory.getInstance().releaseEditor(viewer)
            }
            loaded = false
            body.removeAll()
        }
    }

    override fun getComponent(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent = panel.focusTarget() ?: choice

    override fun getName() = "Side by Side"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified() = false

    override fun isValid() = !disposed && file.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        disposed = true
        scope.cancel()
        runOnEdtWithWriteIntent { panes.forEach { it.release() } }
    }
}
