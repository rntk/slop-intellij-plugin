package dev.insight.codereview

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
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
import dev.insight.agent.findSourceFile
import dev.insight.core.openInEditor
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.model.SkipReason
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.beans.PropertyChangeListener
import javax.swing.JComponent

private val LOG = logger<DeepTopicsEditor>()

/** What a standalone [DeepTopicsEditor] tab is scoped to: a directory, a file, or a single symbol/class. */
sealed interface DeepTopicsTarget {
    val displayName: String

    data class Directory(
        val path: String,
        val absolutePath: String,
        override val displayName: String,
    ) : DeepTopicsTarget

    data class File(
        val path: String,
        val absolutePath: String,
        override val displayName: String,
    ) : DeepTopicsTarget

    data class Symbol(
        val filePath: String,
        val absolutePath: String,
        val symbolName: String,
        val qualifiedName: String?,
        val lines: IntRange,
        override val displayName: String,
    ) : DeepTopicsTarget
}

class DeepTopicsFile(
    val target: DeepTopicsTarget,
) : LightVirtualFile("Deep Topics: ${target.displayName}") {
    init {
        isWritable = false
        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    }
}

fun openDeepTopics(
    project: Project,
    target: DeepTopicsTarget,
) {
    val manager = FileEditorManager.getInstance(project)
    val existing = manager.openFiles.filterIsInstance<DeepTopicsFile>().firstOrNull { it.target == target }
    val file = existing ?: DeepTopicsFile(target)
    file.openInEditor(project)
    // A reused tab reads its source again, so classifying an edited symbol sends and saves its current code.
    if (existing != null) manager.getEditors(existing).filterIsInstance<DeepTopicsEditor>().forEach { it.reload() }
}

/** The source of a [DeepTopicsTarget], or why it could not be read. */
internal sealed interface CodeTargetLoad {
    /** [snapshot] is set for a directory, so the next load reads only changed files. */
    class Loaded(
        val files: List<CodeFile>,
        val snapshot: CodeSnapshot? = null,
        val targetLines: IntRange? = null,
        val targetName: String? = null,
    ) : CodeTargetLoad

    class Missing(
        val message: String,
    ) : CodeTargetLoad
}

/** Reads [target]'s files under the scope loader's eligibility rules; [feature] names the view in skip messages. */
internal suspend fun loadCodeTarget(
    project: Project,
    target: DeepTopicsTarget,
    previous: CodeSnapshot?,
    feature: String,
): CodeTargetLoad {
    suspend fun single(
        path: String,
        absolutePath: String,
        lines: IntRange? = null,
        name: String? = null,
    ): CodeTargetLoad {
        val virtual =
            readAction { findSourceFile(project, path, absolutePath)?.takeIf { it.isValid } }
                ?: return CodeTargetLoad.Missing("$path could not be found.")
        return when (val result = CodeReviewLoader(project).loadFile(path, virtual)) {
            is CodeReviewLoader.LoadResult.Loaded -> CodeTargetLoad.Loaded(listOf(result.file), targetLines = lines, targetName = name)
            is CodeReviewLoader.LoadResult.Skipped ->
                CodeTargetLoad.Missing(
                    if (result.reason == SkipReason.UNREADABLE) {
                        "$path could not be read."
                    } else {
                        "$path is ${result.reason.label}, so $feature skips it."
                    },
                )
        }
    }
    return when (target) {
        is DeepTopicsTarget.Directory -> {
            val snapshot = CodeReviewLoader(project).load(CodeScope(target.path, target.absolutePath, entry = false), previous = previous)
            CodeTargetLoad.Loaded(snapshot.files, snapshot)
        }
        is DeepTopicsTarget.File -> single(target.path, target.absolutePath)
        is DeepTopicsTarget.Symbol -> single(target.filePath, target.absolutePath, target.lines, target.symbolName)
    }
}

class DeepTopicsEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is DeepTopicsFile

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = DeepTopicsEditor(project, file as DeepTopicsFile)

    override fun getEditorTypeId() = "insight-deep-topics"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

internal class DeepTopicsEditor(
    private val project: Project,
    private val file: DeepTopicsFile,
) : UserDataHolderBase(),
    FileEditor {
    private val view = DeepTopicsView(project).also { Disposer.register(this, it) }
    private val scope = uiCoroutineScope(project)
    private var loadJob: Job? = null

    /** The last directory snapshot, so reloading reads only changed files. */
    private var snapshot: CodeSnapshot? = null

    @Volatile private var loaded = false

    init {
        loadTarget()
    }

    /**
     * Reads the target's current source again. The view keeps its topics and classification when nothing changed, and
     * re-extracts symbols, marking edited ones unclassified, when something did.
     */
    internal fun reload() {
        if (loaded) loadTarget()
    }

    private fun loadTarget() {
        val target = file.target
        loadJob?.cancel()
        if (!loaded) view.setLoading("Loading ${target.displayName}…")
        loadJob =
            scope.launch {
                try {
                    val load = loadCodeTarget(project, target, snapshot, "Deep topics")
                    withContext(Dispatchers.EDT) {
                        when (load) {
                            is CodeTargetLoad.Missing -> view.setError(load.message)
                            is CodeTargetLoad.Loaded -> {
                                load.snapshot?.let { snapshot = it }
                                view.updateFiles(load.files, target.displayName, load.targetLines, load.targetName)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Could not load Deep topics for ${target.displayName}", e)
                    withContext(Dispatchers.EDT) {
                        view.setError("Could not load ${target.displayName}: ${e.message ?: e.javaClass.simpleName}")
                    }
                } finally {
                    loaded = true
                }
            }
    }

    /** Selecting the tab again picks up source edited since it was last shown. */
    override fun selectNotify() = reload()

    override fun getComponent(): JComponent = view.component

    override fun getPreferredFocusedComponent(): JComponent = view.component

    override fun getName(): String = "Deep Topics"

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
