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

private val LOG = logger<CodeHeatmapEditor>()

/** What a Code heatmap tab shows: a picked directory, file, or symbol, or the files of a review's scope. */
sealed interface CodeHeatmapSource {
    val displayName: String

    data class Target(
        val target: DeepTopicsTarget,
    ) : CodeHeatmapSource {
        override val displayName get() = target.displayName
    }

    /** [key] names the review, so its tile reuses one tab; [files] are replaced each time the tile opens it. */
    class ReviewFiles(
        val key: String,
        override val displayName: String,
        @Volatile var files: List<CodeFile>,
    ) : CodeHeatmapSource
}

/** An experimental Code heatmap tab for a directory, a file, a symbol, or a review's files. */
class CodeHeatmapFile(
    val source: CodeHeatmapSource,
) : LightVirtualFile("Code Heatmap: ${source.displayName}") {
    constructor(target: DeepTopicsTarget) : this(CodeHeatmapSource.Target(target))

    init {
        isWritable = false
        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    }
}

fun openCodeHeatmap(
    project: Project,
    target: DeepTopicsTarget,
) {
    val manager = FileEditorManager.getInstance(project)
    val source = CodeHeatmapSource.Target(target)
    val existing = manager.openFiles.filterIsInstance<CodeHeatmapFile>().firstOrNull { it.source == source }
    (existing ?: CodeHeatmapFile(source)).openInEditor(project)
    if (existing != null) manager.getEditors(existing).filterIsInstance<CodeHeatmapEditor>().forEach { it.reload() }
}

/** Opens the heatmap of a review's [files] in the tab named [displayName]; [key] tells the reviews apart. */
fun openCodeHeatmapFiles(
    project: Project,
    key: String,
    displayName: String,
    files: List<CodeFile>,
) {
    val manager = FileEditorManager.getInstance(project)
    val existing =
        manager.openFiles.filterIsInstance<CodeHeatmapFile>().firstOrNull { (it.source as? CodeHeatmapSource.ReviewFiles)?.key == key }
    (existing?.source as? CodeHeatmapSource.ReviewFiles)?.files = files
    (existing ?: CodeHeatmapFile(CodeHeatmapSource.ReviewFiles(key, displayName, files))).openInEditor(project)
    if (existing != null) manager.getEditors(existing).filterIsInstance<CodeHeatmapEditor>().forEach { it.reload() }
}

class CodeHeatmapEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is CodeHeatmapFile

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = CodeHeatmapEditor(project, file as CodeHeatmapFile)

    override fun getEditorTypeId() = "insight-code-heatmap"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

internal class CodeHeatmapEditor(
    private val project: Project,
    private val file: CodeHeatmapFile,
) : UserDataHolderBase(),
    FileEditor {
    private val view = CodeHeatmapView(project).also { Disposer.register(this, it) }
    private val scope = uiCoroutineScope(project)
    private var loadJob: Job? = null
    private var snapshot: CodeSnapshot? = null

    @Volatile private var loaded = false

    init {
        loadTarget()
    }

    /** Reads the target's source again; unchanged blocks keep their scores. */
    internal fun reload() {
        if (loaded) loadTarget()
    }

    private fun loadTarget() {
        val source = file.source
        if (source is CodeHeatmapSource.ReviewFiles) {
            view.updateFiles(source.files, source.displayName)
            loaded = true
            return
        }
        val target = (source as CodeHeatmapSource.Target).target
        loadJob?.cancel()
        if (!loaded) view.setLoading("Loading ${target.displayName}…")
        loadJob =
            scope.launch {
                try {
                    val load = loadCodeTarget(project, target, snapshot, "Code heatmap")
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
                    LOG.warn("Could not load the code heatmap for ${target.displayName}", e)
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

    override fun getName(): String = "Code Heatmap"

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
