package dev.insight.canvas

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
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
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.testFramework.LightVirtualFile
import dev.insight.InsightBundle
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatProfile
import dev.insight.agent.projectContextTools
import dev.insight.callgraph.CallGraphService
import dev.insight.callgraph.ProgressiveSchematic
import dev.insight.chat.LlmChatBackend
import dev.insight.core.ProjectPaths
import dev.insight.core.openInEditor
import dev.insight.llm.CompletionFn
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredContextChars
import dev.insight.ui.CANVAS_SESSION_NOTIFICATION_GROUP
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The ports a canvas session talks to: where sessions are saved ([store], null when the project has none), the model
 * that writes summaries ([complete], created per summary) and each chat's backend, created per reply for a card, or
 * for the root card too, with the canvas [CanvasActions] its tools use. [assistantBackend] creates the board
 * assistant's backend from the canvas actions, the view's current state and the model id its subagents use (null:
 * the orchestrator's); null when the session offers none. Tests pass fakes.
 */
internal class CanvasSessionServices(
    val store: CanvasSessionStore?,
    val complete: () -> CompletionFn,
    val summaryTools: () -> List<dev.insight.agent.ChatTool> = { emptyList() },
    val maxContextChars: () -> Int = { 64_000 },
    val symbolSummaries: SymbolSummaryCache? = null,
    val assistantBackend: ((CanvasActions, () -> CanvasViewState, String?) -> ChatBackend)? = null,
    val chatBackend: (CanvasActions, String) -> ChatBackend,
) {
    companion object {
        fun forProject(project: Project) =
            CanvasSessionServices(
                CanvasSessionStore.forProject(project),
                { ChatSettings.getInstance().deferredCompletion() },
                { projectContextTools(project) },
                { configuredContextChars() },
                project.service<SymbolSummaryCache>(),
                { actions, view, subagentModel ->
                    // Created in the turn, so the default resolves the orchestrator's model selected for it.
                    val orchestrator = ChatSettings.getInstance().deferredCompletion()
                    CanvasAssistantBackend(
                        orchestrator,
                        { projectContextTools(project) },
                        actions,
                        view,
                        configuredChatBudget(ChatProfile.ASSISTANT),
                        subagent = subagentModel?.let { ChatSettings.getInstance().deferredCompletion(it) } ?: orchestrator,
                    )
                },
            ) { actions, cardId ->
                val canvas = canvasToolRegistry(actions, cardId)
                LlmChatBackend(
                    ChatSettings.getInstance().deferredCompletion(),
                    projectContextTools(project) + canvas.select(*CANVAS_CHAT_TOOLS.toTypedArray()),
                    canvasChatPrompt,
                    configuredChatBudget(ChatProfile.FOCUSED),
                    context = { canvasChainContext(actions.session, cardId, actions.source(CANVAS_ROOT)) },
                    images = { canvasContextImages(actions.session, cardId) },
                    contextLabel = if (cardId == CANVAS_ROOT) "Canvas file" else "Canvas chain",
                    registry = canvas,
                )
            }
    }
}

/**
 * A canvas session of [source] in an editor tab: its graph [exploration] with FILE symbol [root], and the [session] shown.
 * [diffs] holds unified patches by absolute file path, for files opened from a diff whose new side is the shown source.
 * All three are dropped once the last editor of the tab closes; see [release].
 * Assign a neutral file type so the source extension in the tab title does not activate another editor provider.
 */
internal class CanvasSessionFile(
    val source: VirtualFile,
    val rootPath: String,
    exploration: ProgressiveSchematic,
    val root: Int?,
    session: CanvasSession,
    diffs: Map<String, String> = emptyMap(),
) : LightVirtualFile("Canvas: ${source.name}", PlainTextFileType.INSTANCE, "") {
    private class Content(
        val exploration: ProgressiveSchematic,
        @Volatile var session: CanvasSession,
        val diffs: Map<String, String>,
        /** Each diff file's stamp while its source still matched the diff's new side. */
        val diffStamps: Map<String, Long?>,
    )

    /**
     * What this tab shows; null once its last editor closed. The IDE's recent-file and navigation history keeps closed
     * files alive, so a closed tab must not keep its graph, chats and patches with it.
     */
    @Volatile private var content: Content? = Content(exploration, session, diffs, diffs.keys.associateWith(::diffStamp))

    private val shown: Content get() = checkNotNull(content) { "Canvas tab was already released" }

    val exploration: ProgressiveSchematic get() = shown.exploration
    val diffs: Map<String, String> get() = shown.diffs
    var session: CanvasSession
        get() = shown.session
        set(value) {
            shown.session = value
        }

    internal val isReleased: Boolean get() = content == null

    /** Editors showing this file; EDT only. */
    private var editors = 0

    internal fun acquire() {
        check(!isReleased) { "Canvas tab was already released" }
        editors++
    }

    internal fun release(project: Project) {
        if (--editors > 0) return
        // Moving a tab to another window disposes its editor before reopening it; release only a tab that stays closed.
        ApplicationManager.getApplication().invokeLater {
            if (editors == 0 && (project.isDisposed || !FileEditorManager.getInstance(project).isFileOpen(this))) {
                content = null
                setValid(false)
            }
        }
    }

    /** Optional 0-based line to reveal on the root card when the session opens or is focused. */
    @Volatile var initialLine: Int? = null

    /** [diffs] of the files not edited since; an edited file's patch no longer numbers its current lines. Empty once released. */
    val currentDiffs: Map<String, String>
        get() = content?.let { shown -> shown.diffs.filterKeys { shown.diffStamps[it] == diffStamp(it) } }.orEmpty()

    private fun diffStamp(path: String): Long? =
        (
            source.fileSystem.findFileByPath(path)
                ?: LocalFileSystem.getInstance().findFileByPath(path)
        )?.let {
            FileDocumentManager.getInstance().getCachedDocument(it)?.modificationStamp ?: it.modificationStamp
        }
}

/** Opens a canvas session of the selected file: the most recent saved one, else a new one. */
class OpenCanvasSessionAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = project != null &&
            file != null &&
            !file.isDirectory &&
            ProjectFileIndex.getInstance(project).isInContent(file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        openCanvasSession(project, file)
    }
}

private val canvasSessionLog = logger<OpenCanvasSessionAction>()

/** Shows the canvas session of [file] in an editor tab: the open one, else a saved or new one. */
internal fun openCanvasSession(
    project: Project,
    file: VirtualFile,
    line: Int? = null,
) {
    val targetLine = line?.let { (it - 1).coerceAtLeast(0) }
    val manager = FileEditorManager.getInstance(project)
    manager.openFiles.filterIsInstance<CanvasSessionFile>().firstOrNull { it.source == file }?.let { existing ->
        existing.initialLine = targetLine
        openCanvasSessionTab(project, existing)
        return
    }

    fun showNotice(
        text: String,
        type: NotificationType = NotificationType.WARNING,
    ) {
        notifyWorkbench(project, "Canvas session: ${file.name}", text, type, CANVAS_SESSION_NOTIFICATION_GROUP)
    }
    project.service<CallGraphService>().scope.launch(Dispatchers.EDT) {
        try {
            canvasSessionLog.info("Opening canvas session for ${file.path}")
            val opened = withBackgroundProgress(project, "Opening canvas session: ${file.name}") { openCanvasSessionFile(project, file) }
            if (opened == null) {
                canvasSessionLog.warn("Canvas session source is unavailable or unsupported: ${file.path}")
                showNotice("This file is no longer available.")
            } else {
                val target = manager.openFiles.filterIsInstance<CanvasSessionFile>().firstOrNull { it.source == file } ?: opened
                if (targetLine != null) target.initialLine = targetLine
                openCanvasSessionTab(project, target)
                canvasSessionLog.info("Opened canvas session ${target.session.id} for ${file.path}")
            }
        } catch (e: CancellationException) {
            canvasSessionLog.info("Canvas session cancelled for ${file.path}")
            showNotice("Canvas session cancelled. Choose Canvas Session to retry.")
            throw e
        } catch (e: Throwable) {
            if (e is ProcessCanceledException) {
                canvasSessionLog.info("Canvas session cancelled for ${file.path}")
                showNotice("Canvas session cancelled. Choose Canvas Session to retry.")
                throw e
            }
            if (e is ControlFlowException) throw e
            canvasSessionLog.warn("Unable to open canvas session for ${file.path}", e)
            showNotice(
                "Unable to open canvas session: ${e.message ?: e.javaClass.simpleName}. See the IDE log for details.",
                NotificationType.ERROR,
            )
        }
    }
}

/**
 * The canvas session of [file]: its graph, and the most recent saved session of it from [store] or a new one; null
 * when the file cannot be shown. Graph construction and saved-session reads run in the background.
 * [diffs] as in [CanvasSessionFile].
 */
internal suspend fun openCanvasSessionFile(
    project: Project,
    file: VirtualFile,
    store: CanvasSessionStore? = CanvasSessionStore.forProject(project),
    saved: CanvasSession? = null,
    diffs: Map<String, String> = emptyMap(),
): CanvasSessionFile? {
    val (exploration, root) = openExploration(project, file) ?: return null
    val rootPath = ProjectPaths.relativeSuspending(project, file.path)
    val session =
        saved ?: withContext(Dispatchers.IO) {
            store?.list(rootPath)?.firstNotNullOfOrNull { entry ->
                store.load(entry.id)?.takeIf { it.directoryInitialized == file.isDirectory }
            }
        } ?: CanvasSession.new(rootPath, file.name, directory = file.isDirectory)
    return CanvasSessionFile(file, rootPath, exploration, root, session, diffs)
}

/** Called on the EDT after loading a saved session; reuse its file's tab when it is already open. */
internal suspend fun showSavedCanvasSession(
    project: Project,
    source: VirtualFile,
    session: CanvasSession,
): Boolean {
    val manager = FileEditorManager.getInstance(project)
    val existing = manager.openFiles.filterIsInstance<CanvasSessionFile>().firstOrNull { it.source == source }
    if (existing != null) {
        existing.openInEditor(project)
        manager.getEditors(existing).filterIsInstance<CanvasSessionEditor>().forEach { it.selectSession(session) }
        return true
    }
    val opened = withContext(Dispatchers.Default) { openCanvasSessionFile(project, source, saved = session) } ?: return false
    opened.openInEditor(project)
    return true
}

/** Outcome of [deleteCanvasSession]; only [FAILED] means something went wrong that the IDE log explains. */
internal enum class CanvasDeleteResult {
    DELETED,
    NOT_FOUND,

    /** Another discard of the same session is already running. */
    BUSY,

    /** The project is disposed or has no session store. */
    UNAVAILABLE,

    /** The file could not be removed; the store logged why. */
    FAILED,

    ;

    /** True when the session no longer exists on disk. */
    val gone: Boolean get() = this == DELETED || this == NOT_FOUND

    /** A user-facing explanation when the session is still on disk, null when it is gone. */
    val failureMessage: String?
        get() =
            when (this) {
                DELETED, NOT_FOUND -> null
                BUSY -> InsightBundle.message("dialog.canvas.delete.busy")
                UNAVAILABLE -> InsightBundle.message("dialog.canvas.delete.unavailable")
                FAILED -> InsightBundle.message("dialog.canvas.delete.failed")
            }
}

/** Discards the saved session and closes any editor tabs currently showing it. */
internal suspend fun deleteCanvasSession(
    project: Project,
    id: String,
): CanvasDeleteResult =
    withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext CanvasDeleteResult.UNAVAILABLE
        val store = CanvasSessionStore.forProject(project) ?: return@withContext CanvasDeleteResult.UNAVAILABLE
        val manager = FileEditorManager.getInstance(project)
        val editors =
            manager
                .allEditors
                .filterIsInstance<CanvasSessionEditor>()
                .filter { it.activePanel.model.session.id == id }
        val panels = editors.map { it.activePanel }
        if (panels.any { it.discarding }) return@withContext CanvasDeleteResult.BUSY
        withContext(NonCancellable) {
            panels.forEach(CanvasSessionPanel::beginDiscard)
            val result =
                try {
                    withContext(Dispatchers.IO) {
                        panels.forEach(CanvasSessionPanel::flushForDiscard)
                        when (store.delete(id)) {
                            CanvasSessionStore.DeleteResult.DELETED -> CanvasDeleteResult.DELETED
                            CanvasSessionStore.DeleteResult.NOT_FOUND -> CanvasDeleteResult.NOT_FOUND
                            CanvasSessionStore.DeleteResult.FAILED -> CanvasDeleteResult.FAILED
                        }
                    }
                } catch (e: Throwable) {
                    panels.forEach(CanvasSessionPanel::cancelDiscard)
                    throw e
                }
            if (result.gone) {
                if (!project.isDisposed) {
                    editors
                        .filter { !it.isDisposed && it.activePanel.model.session.id == id }
                        .map(CanvasSessionEditor::getFile)
                        .distinct()
                        .forEach(manager::closeFile)
                }
            } else {
                panels.forEach(CanvasSessionPanel::cancelDiscard)
            }
            result
        }
    }

class CanvasSessionEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is CanvasSessionFile && !file.isReleased

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = CanvasSessionEditor(project, file as CanvasSessionFile, CanvasSessionServices.forProject(project))

    override fun getEditorTypeId() = "insight-canvas-session"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Opens [file] in its editor tab and reveals [CanvasSessionFile.initialLine] on any open canvas editor for it. */
internal fun openCanvasSessionTab(
    project: Project,
    file: CanvasSessionFile,
) {
    val targetLine = file.initialLine
    val manager = FileEditorManager.getInstance(project)
    file.openInEditor(project)
    if (targetLine != null) {
        manager.getEditors(file).filterIsInstance<CanvasSessionEditor>().forEach { it.revealLine(targetLine) }
    }
}

internal fun activeCanvasSessionPanel(
    project: Project,
    file: CanvasSessionFile,
): CanvasSessionPanel? =
    FileEditorManager
        .getInstance(project)
        .getEditors(file)
        .filterIsInstance<CanvasSessionEditor>()
        .firstOrNull()
        ?.activePanel

/** Shows one session of the file at a time; switching sessions replaces the panel. */
private class CanvasSessionEditor(
    private val project: Project,
    private val file: CanvasSessionFile,
    private val services: CanvasSessionServices,
) : UserDataHolderBase(),
    FileEditor {
    private val holder = JPanel(BorderLayout())
    private var panel = create(file.session)
    private var tabSelected = true
    private var disposed = false

    init {
        // Last, so an editor that failed to build its panel does not count as showing the file.
        file.acquire()
    }

    internal val activePanel: CanvasSessionPanel get() = panel
    internal val isDisposed: Boolean get() = disposed

    fun selectSession(session: CanvasSession) {
        if (panel.model.session.id != session.id) switchTo(session)
    }

    fun revealLine(line: Int) {
        panel.revealInitialLine(line)
    }

    private fun create(session: CanvasSession) =
        CanvasSessionPanel(project, file, session, services, onSwitch = ::switchTo).also {
            Disposer.register(this, it)
            holder.add(it, BorderLayout.CENTER)
        }

    private fun switchTo(session: CanvasSession) {
        if (disposed) return
        keepFocusWithin(holder) {
            Disposer.dispose(panel)
            holder.remove(panel)
            file.session = session
            panel = create(session)
        }
        if (!tabSelected) panel.editors.setTabSelected(false)
        holder.revalidate()
        holder.repaint()
    }

    override fun selectNotify() {
        tabSelected = true
        if (!disposed) panel.editors.setTabSelected(true)
    }

    override fun deselectNotify() {
        tabSelected = false
        if (!disposed) panel.editors.setTabSelected(false)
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
        if (disposed) return
        disposed = true
        try {
            Disposer.dispose(panel)
        } finally {
            file.release(project)
        }
    }
}
