package dev.insight.codereview

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.insight.core.openInEditor
import dev.insight.model.CodeFile
import dev.insight.model.CodeSnapshot
import dev.insight.ui.firstItem
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.beans.PropertyChangeListener
import javax.swing.JComponent

private val LOG = logger<CodeMatchEditor>()

private const val PROJECT_SCOPE_NOTICE = "Project search: every source file in the project."

/** What a Code match tab shows: a picked directory, file, or symbol, or the files of a review's scope. */
sealed interface CodeMatchSource {
    val displayName: String

    data class Target(
        val target: DeepTopicsTarget,
    ) : CodeMatchSource {
        override val displayName get() = target.displayName
    }

    /** [key] names the review, so its tile reuses one tab; [files] are replaced each time the tile opens it. */
    class ReviewFiles(
        val key: String,
        override val displayName: String,
        @Volatile var files: List<CodeFile>,
        val scopeNotice: String? = null,
    ) : CodeMatchSource
}

/** An editor tab for matching a reference symbol or snippet + query against the files in scope. */
class CodeMatchFile(
    val source: CodeMatchSource,
) : LightVirtualFile("Code Match: ${source.displayName}") {
    constructor(target: DeepTopicsTarget) : this(CodeMatchSource.Target(target))

    /** Where the next editor shown for this file scrolls, and the reference it picks; taken once. */
    @Volatile internal var focus: CodeMatchFocus? = null

    internal fun takeFocus(): CodeMatchFocus? = focus.also { focus = null }

    init {
        isWritable = false
        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    }
}

/** Opens Code match for [target]. */
fun openCodeMatch(
    project: Project,
    target: DeepTopicsTarget,
) = openCodeMatch(project, target, null)

/** Opens Code match for [target]; [focus] scrolls to the picked code and can set the reference. */
internal fun openCodeMatch(
    project: Project,
    target: DeepTopicsTarget,
    focus: CodeMatchFocus?,
) {
    val manager = FileEditorManager.getInstance(project)
    val source = CodeMatchSource.Target(target)
    val existing = manager.openFiles.filterIsInstance<CodeMatchFile>().firstOrNull { it.source == source }
    (existing ?: CodeMatchFile(source)).also { it.focus = focus }.openInEditor(project)
    if (existing != null) manager.getEditors(existing).filterIsInstance<CodeMatchEditor>().forEach { it.reload() }
}

/**
 * Opens Code match for a review's [files] in the tab named [displayName]; [key] tells the reviews apart. [focus] scrolls to
 * the picked code and can set the reference.
 */
internal fun openCodeMatchFiles(
    project: Project,
    key: String,
    displayName: String,
    files: List<CodeFile>,
    scopeNotice: String? = null,
    focus: CodeMatchFocus? = null,
) {
    val manager = FileEditorManager.getInstance(project)
    val existing =
        manager.openFiles.filterIsInstance<CodeMatchFile>().firstOrNull { (it.source as? CodeMatchSource.ReviewFiles)?.key == key }
    (existing?.source as? CodeMatchSource.ReviewFiles)?.files = files
    (existing ?: CodeMatchFile(CodeMatchSource.ReviewFiles(key, displayName, files, scopeNotice)))
        .also { it.focus = focus }
        .openInEditor(project)
    if (existing != null) manager.getEditors(existing).filterIsInstance<CodeMatchEditor>().forEach { it.reload() }
}

class CodeMatchEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is CodeMatchFile

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = CodeMatchEditor(project, file as CodeMatchFile)

    override fun getEditorTypeId() = "insight-code-match"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

internal class CodeMatchEditor(
    private val project: Project,
    private val file: CodeMatchFile,
) : UserDataHolderBase(),
    FileEditor {
    private val view = CodeMatchView(project).also { Disposer.register(this, it) }
    private val scope = uiCoroutineScope(project)
    private var loadJob: Job? = null
    private var snapshot: CodeSnapshot? = null

    @Volatile private var loaded = false

    init {
        loadTarget()
        applyFocus()
    }

    /** Reads the target's source again; unchanged blocks keep their cached scores. */
    internal fun reload() {
        if (loaded) loadTarget()
        applyFocus()
    }

    private fun applyFocus() {
        file.takeFocus()?.let(view::focus)
    }

    private fun loadTarget() {
        val source = file.source
        if (source is CodeMatchSource.ReviewFiles) {
            view.updateFiles(source.files, source.displayName, scopeNotice = source.scopeNotice)
            loaded = true
            return
        }
        val target = (source as CodeMatchSource.Target).target
        loadJob?.cancel()
        if (!loaded) view.setLoading("Loading ${target.displayName}…")
        loadJob =
            scope.launch {
                try {
                    val load = loadCodeTarget(project, target, snapshot, "Code match")
                    withContext(Dispatchers.EDT) {
                        when (load) {
                            is CodeTargetLoad.Missing -> view.setError(load.message)
                            is CodeTargetLoad.Loaded -> {
                                load.snapshot?.let { snapshot = it }
                                view.updateFiles(
                                    load.files,
                                    target.displayName,
                                    load.targetLines,
                                    load.targetName,
                                    PROJECT_SCOPE_NOTICE.takeIf { target is DeepTopicsTarget.Directory && target.path.isEmpty() },
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Could not load Code match for ${target.displayName}", e)
                    withContext(
                        Dispatchers.EDT,
                    ) { view.setError("Could not load ${target.displayName}: ${e.message ?: e.javaClass.simpleName}") }
                } finally {
                    loaded = true
                }
            }
    }

    override fun selectNotify() = reload()

    override fun getComponent(): JComponent = view.component

    override fun getPreferredFocusedComponent(): JComponent = view.component.firstItem() ?: view.queryField

    override fun getName(): String = "Code Match"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = file.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        loadJob?.cancel()
        loadJob = null
        scope.cancel()
    }
}
