package dev.insight.canvas

import dev.insight.agent.ChatProfile
import dev.insight.settings.configuredChatBudget
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.testFramework.LightVirtualFile
import dev.insight.agent.ChatBackend
import dev.insight.agent.projectContextTools
import dev.insight.callgraph.CallGraphService
import dev.insight.callgraph.ProgressiveSchematic
import dev.insight.chat.LlmChatBackend
import dev.insight.llm.CompletionFn
import dev.insight.settings.configuredContextChars
import dev.insight.settings.ChatSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The ports a canvas session talks to: where sessions are saved ([store], null when the project has none), the model
 * that writes summaries ([complete], created per summary) and each chat's backend, created per reply for a card, or
 * for the root card too, with the canvas [CanvasActions] its tools use. Tests pass fakes.
 */
internal class CanvasSessionServices(
    val store: CanvasSessionStore?,
    val complete: () -> CompletionFn,
    val summaryTools: () -> List<dev.insight.agent.ChatTool> = { emptyList() },
    val maxContextChars: () -> Int = { 64_000 },
    val symbolSummaries: SymbolSummaryCache? = null,
    val chatBackend: (CanvasActions, String) -> ChatBackend,
) {
    companion object {
        fun forProject(project: Project) = CanvasSessionServices(
            CanvasSessionStore.forProject(project),
            { ChatSettings.getInstance().createClient()::complete },
            { projectContextTools(project) },
            { configuredContextChars() },
            project.service<SymbolSummaryCache>(),
        ) { actions, cardId ->
            val canvas = canvasToolRegistry(actions, cardId)
            LlmChatBackend(ChatSettings.getInstance().createClient()::complete,
                projectContextTools(project) + canvas.select(*CANVAS_CHAT_TOOLS.toTypedArray()), canvasChatPrompt,
                configuredChatBudget(ChatProfile.FOCUSED),
                context = { canvasChainContext(actions.session, cardId, actions.source(CANVAS_ROOT)) },
                images = { canvasContextImages(actions.session, cardId) },
                contextLabel = if (cardId == CANVAS_ROOT) "Canvas file" else "Canvas chain",
                registry = canvas)
        }
    }
}

/**
 * A canvas session of [source] in an editor tab: its graph [exploration] with FILE symbol [root], and the [session] shown.
 * [diffs] holds unified patches by absolute file path, for files opened from a diff whose new side is the shown source.
 */
internal class CanvasSessionFile(
    val source: VirtualFile,
    val rootPath: String,
    val exploration: ProgressiveSchematic,
    val root: Int?,
    session: CanvasSession,
    val diffs: Map<String, String> = emptyMap(),
) : LightVirtualFile("Canvas: ${source.name}") {
    @Volatile var session: CanvasSession = session
    /** Optional 0-based line to reveal on the root card when the session opens or is focused. */
    @Volatile var initialLine: Int? = null

    /** Each diff file's stamp while its source still matched the diff's new side. */
    private val diffStamps = diffs.keys.associateWith(::diffStamp)

    /** [diffs] of the files not edited since; an edited file's patch no longer numbers its current lines. */
    val currentDiffs: Map<String, String> get() = diffs.filterKeys { diffStamps[it] == diffStamp(it) }

    private fun diffStamp(path: String): Long? = (source.fileSystem.findFileByPath(path) ?: LocalFileSystem.getInstance().findFileByPath(path))?.let {
        FileDocumentManager.getInstance().getCachedDocument(it)?.modificationStamp ?: it.modificationStamp
    }
}

/** Opens a canvas session of the selected file: the most recent saved one, else a new one. */
class OpenCanvasSessionAction : AnAction() {
    private val log = logger<OpenCanvasSessionAction>()
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = project != null && file != null && !file.isDirectory &&
            ProjectFileIndex.getInstance(project).isInContent(file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        open(project, file)
    }

    /** Shows the canvas session of [file] in an editor tab: the open one, else a saved or new one. */
    internal fun open(project: Project, file: VirtualFile, line: Int? = null) {
        val targetLine = line?.let { (it - 1).coerceAtLeast(0) }
        val manager = FileEditorManager.getInstance(project)
        manager.openFiles.filterIsInstance<CanvasSessionFile>().firstOrNull { it.source == file }?.let { existing ->
            existing.initialLine = targetLine
            openCanvasSessionTab(project, existing)
            return
        }
        fun showNotice(text: String, type: NotificationType = NotificationType.WARNING) {
            if (project.isDisposed) return
            NotificationGroupManager.getInstance().getNotificationGroup("Insight Canvas Session")
                .createNotification("Canvas session: ${file.name}", text, type).notify(project)
        }
        project.service<CallGraphService>().scope.launch(Dispatchers.EDT) {
            try {
                log.info("Opening canvas session for ${file.path}")
                val opened = withBackgroundProgress(project, "Opening canvas session: ${file.name}") { openCanvasSessionFile(project, file) }
                if (opened == null) {
                    log.warn("Canvas session source is unavailable or unsupported: ${file.path}")
                    showNotice("This file cannot be shown. Check that its language plugin is enabled and the file is included in project content.")
                } else {
                    val target = manager.openFiles.filterIsInstance<CanvasSessionFile>().firstOrNull { it.source == file } ?: opened
                    if (targetLine != null) target.initialLine = targetLine
                    openCanvasSessionTab(project, target)
                    log.info("Opened canvas session ${target.session.id} for ${file.path}")
                }
            } catch (e: CancellationException) {
                log.info("Canvas session cancelled for ${file.path}")
                showNotice("Canvas session cancelled. Choose Canvas Session to retry.")
                throw e
            } catch (e: Throwable) {
                if (e is ProcessCanceledException) {
                    log.info("Canvas session cancelled for ${file.path}")
                    showNotice("Canvas session cancelled. Choose Canvas Session to retry.")
                    throw e
                }
                if (e is ControlFlowException) throw e
                log.warn("Unable to open canvas session for ${file.path}", e)
                showNotice("Unable to open canvas session: ${e.message ?: e.javaClass.simpleName}. See the IDE log for details.",
                    NotificationType.ERROR)
            }
        }
    }
}

/**
 * The canvas session of [file]: its graph, and the most recent saved session of it from [store] or a new one; null
 * when the file cannot be shown. Graph construction and saved-session reads run in the background.
 * [diffs] as in [CanvasSessionFile].
 */
internal suspend fun openCanvasSessionFile(project: Project, file: VirtualFile,
    store: CanvasSessionStore? = CanvasSessionStore.forProject(project), saved: CanvasSession? = null,
    diffs: Map<String, String> = emptyMap()): CanvasSessionFile? {
    val (exploration, root) = openExploration(project, file) ?: return null
    val rootPath = relativePath(project, file.path)
    val session = saved ?: withContext(Dispatchers.IO) {
        store?.list(rootPath)?.firstNotNullOfOrNull { entry ->
            store.load(entry.id)?.takeIf { it.directoryInitialized == file.isDirectory }
        }
    } ?: CanvasSession.new(rootPath, file.name, directory = file.isDirectory)
    return CanvasSessionFile(file, rootPath, exploration, root, session, diffs)
}

/** Called on the EDT after loading a saved session; reuse its file's tab when it is already open. */
internal suspend fun showSavedCanvasSession(project: Project, source: VirtualFile, session: CanvasSession): Boolean {
    val manager = FileEditorManager.getInstance(project)
    val existing = manager.openFiles.filterIsInstance<CanvasSessionFile>().firstOrNull { it.source == source }
    if (existing != null) {
        manager.openFile(existing, true)
        manager.getEditors(existing).filterIsInstance<CanvasSessionEditor>().forEach { it.selectSession(session) }
        return true
    }
    val opened = withContext(Dispatchers.Default) { openCanvasSessionFile(project, source, saved = session) } ?: return false
    manager.openFile(opened, true)
    return true
}

/** Called on the EDT: deletes session [id] from an open canvas editor that shows it; false when none does. */
internal fun discardOpenCanvasSession(project: Project, id: String): Boolean {
    val manager = FileEditorManager.getInstance(project)
    return manager.openFiles.filterIsInstance<CanvasSessionFile>().any { file ->
        manager.getEditors(file).filterIsInstance<CanvasSessionEditor>().any { it.discardSession(id) }
    }
}

class CanvasSessionEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is CanvasSessionFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        CanvasSessionEditor(project, file as CanvasSessionFile, CanvasSessionServices.forProject(project))
    override fun getEditorTypeId() = "insight-canvas-session"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Opens [file] in its editor tab and reveals [CanvasSessionFile.initialLine] on any open canvas editor for it. */
internal fun openCanvasSessionTab(project: Project, file: CanvasSessionFile) {
    val targetLine = file.initialLine
    val manager = FileEditorManager.getInstance(project)
    manager.openFile(file, true)
    if (targetLine != null) {
        manager.getEditors(file).filterIsInstance<CanvasSessionEditor>().forEach { it.revealLine(targetLine) }
    }
}

internal fun activeCanvasSessionPanel(project: Project, file: CanvasSessionFile): CanvasSessionPanel? =
    FileEditorManager.getInstance(project).getEditors(file).filterIsInstance<CanvasSessionEditor>().firstOrNull()?.activePanel

/** Shows one session of the file at a time; switching sessions replaces the panel. */
private class CanvasSessionEditor(private val project: Project, private val file: CanvasSessionFile,
    private val services: CanvasSessionServices) : UserDataHolderBase(), FileEditor {
    private val holder = JPanel(BorderLayout())
    private var panel = create(file.session)
    private var disposed = false

    internal val activePanel: CanvasSessionPanel get() = panel

    fun selectSession(session: CanvasSession) {
        if (panel.model.session.id != session.id) switchTo(session)
    }

    fun revealLine(line: Int) {
        panel.revealInitialLine(line)
    }

    /** Deletes [id] when this editor shows it; returns whether it did. */
    fun discardSession(id: String): Boolean {
        if (panel.model.session.id != id) return false
        panel.discard()
        return true
    }

    private fun create(session: CanvasSession) = CanvasSessionPanel(project, file, session, services, onSwitch = ::switchTo).also {
        Disposer.register(this, it)
        holder.add(it, BorderLayout.CENTER)
    }

    private fun switchTo(session: CanvasSession) {
        if (disposed) return
        Disposer.dispose(panel)
        holder.remove(panel)
        file.session = session
        panel = create(session)
        holder.revalidate()
        holder.repaint()
    }

    override fun getComponent(): JComponent = holder
    override fun getPreferredFocusedComponent(): JComponent = panel.canvas
    override fun getName() = "Canvas Session"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) = Unit
    override fun isModified() = false
    override fun isValid() = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun dispose() {
        disposed = true
        Disposer.dispose(panel)
    }
}
