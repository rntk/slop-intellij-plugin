package dev.insight.ui

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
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
import com.intellij.openapi.util.TextRange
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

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
    private val panel = JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(8) }
    private val scope = uiCoroutineScope(project)
    private val strip = SourceColumnStrip(panel) { panes.map { it.viewer } }
    private val panes = file.locations.mapIndexed { index, location -> Column(index, location) }
    private val choice = ComboBox(file.locations.mapIndexed { index, location -> "${index + 1}. ${location.title}" }.toTypedArray())

    init {
        panel.add(
            JPanel(FlowLayout(FlowLayout.LEFT)).apply {
                add(JLabel("Go to step:"))
                add(choice)
                add(JButton("Previous").apply { addActionListener { move(-1) } })
                add(JButton("Next").apply { addActionListener { move(1) } })
            },
            BorderLayout.NORTH,
        )
        panel.add(strip.scroll, BorderLayout.CENTER)
        panel.firstFocus {
            panes
                .getOrNull(choice.selectedIndex)
                ?.viewer
                ?.editor
                ?.contentComponent
        }
        panes.forEach(strip.columns::add)
        choice.addActionListener { reveal(choice.selectedIndex) }
        strip.scroll.viewport.addChangeListener { strip.updateVisible() }
        strip.updateVisible()
    }

    private fun move(delta: Int) {
        if (panes.isNotEmpty()) choice.selectedIndex = (choice.selectedIndex + delta).coerceIn(panes.indices)
    }

    private fun reveal(index: Int) {
        if (strip.disposed || index !in panes.indices) return
        strip.scroll.viewport.viewSize = strip.columns.preferredSize
        strip.scrollTo(index)
        strip.updateVisible()
        panes[index].viewer.goToTarget()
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
        val viewer = StepViewer(step)

        init {
            strip.fit(this, 600)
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
                                    if (!strip.disposed && !project.isDisposed && target != null) {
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
            add(viewer, BorderLayout.CENTER)
        }
    }

    private inner class StepViewer(
        private val step: SourceChainLocation,
    ) : SourceColumnViewer(project, scope, strip.focusHost) {
        override fun immediate(): ColumnSource? {
            val target = cachedFile(step) ?: return if (step.path.isBlank()) unavailable() else null
            return FileDocumentManager.getInstance().getCachedDocument(target)?.let { text(target, it) }
        }

        override suspend fun read(): ColumnSource {
            val target = resolveAsync(step) ?: return unavailable()
            val document =
                withContext(Dispatchers.IO) {
                    readAction {
                        if (!target.isValid || target.isDirectory) null else FileDocumentManager.getInstance().getDocument(target)
                    }
                }
            return document?.let { text(target, it) } ?: unavailable()
        }

        private fun unavailable() = ColumnSource.Unavailable("Source is no longer available.")

        private fun text(
            target: VirtualFile,
            document: Document,
        ) = ColumnSource.Text(
            document,
            { EditorHighlighterFactory.getInstance().createEditorHighlighter(project, target) },
            ::stepRange,
        )

        /** The step's lines as far as the document still has them; null when it is empty. */
        private fun stepRange(document: Document): TextRange? {
            if (document.lineCount == 0) return null
            val first = step.line.coerceIn(0, document.lineCount - 1)
            val last = step.endLine.coerceIn(first, document.lineCount - 1)
            return TextRange(document.getLineStartOffset(first), document.getLineEndOffset(last))
        }

        override fun configure(viewer: EditorEx) {
            viewer.settings.isFoldingOutlineShown = true
            viewer.settings.isAutoCodeFoldingEnabled = false
        }

        override fun targetOffset(document: Document): Int = stepRange(document)?.startOffset ?: 0
    }

    override fun getComponent(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent = panel.focusTarget() ?: choice

    override fun getName() = "Side by Side"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified() = false

    override fun isValid() = !strip.disposed && file.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        scope.cancel()
        strip.dispose()
    }
}
