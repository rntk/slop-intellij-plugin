package dev.insight.codereview

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.StatusBar
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.InsightBundle
import dev.insight.agent.findSourceFile
import dev.insight.core.ProjectPaths
import dev.insight.ui.WORKBENCH_NOTIFICATION_GROUP
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Review canvas pages that can be opened for a picked file, directory, or fixed set of files. */
internal enum class ScopedReviewView {
    TOPICS,
    DEEP_TOPICS,
    ATOMS,
    ERROR_HANDLING,
}

/** Reads the current source of an explicit list of project files, deduplicating and recording skipped entries. */
internal suspend fun loadFilesSnapshot(
    project: Project,
    paths: List<String>,
    label: String?,
    absolutePaths: Map<String, String> = emptyMap(),
): CodeSnapshot {
    val loader = CodeReviewLoader(project)
    val files = mutableListOf<CodeFile>()
    val skipped = mutableListOf<SkippedFile>()
    val seen = hashSetOf<String>()
    val limits = CodeLimits()
    val roots = ProjectPaths.rootPathsSuspending(project)
    var totalChars = 0L
    for (path in paths) {
        val absolutePath = absolutePaths[path]
        val file =
            readAction {
                findSourceFile(project, path, absolutePath)
                    ?: ProjectPaths.find(project, path)?.takeIf { it.isValid && !it.isDirectory }
                    ?: absolutePath?.let { ProjectPaths.findAbsolute(project, it) }?.takeIf { it.isValid && !it.isDirectory }
            }
        if (file == null) {
            skipped += SkippedFile(path, SkipReason.UNREADABLE)
            continue
        }
        if (!seen.add(file.path)) continue
        val reviewPath = ProjectPaths.relativeToRoots(file.path, roots)
        if (files.size >= limits.maxFiles || totalChars >= limits.maxTotalChars) {
            skipped += SkippedFile(reviewPath, SkipReason.LIMIT)
            continue
        }
        when (val result = loader.loadFile(reviewPath, file, limits)) {
            is CodeReviewLoader.LoadResult.Loaded -> {
                if (totalChars + result.file.text.length > limits.maxTotalChars) {
                    skipped += SkippedFile(reviewPath, SkipReason.LIMIT)
                } else {
                    files += result.file
                    totalChars += result.file.text.length
                }
            }
            is CodeReviewLoader.LoadResult.Skipped -> skipped += SkippedFile(reviewPath, result.reason)
        }
    }
    val scope =
        CodeScope(
            commonFolder(files.map { it.path }),
            "",
            filePaths = files.map { it.path }.sorted().ifEmpty { paths.sorted() },
            label = label,
        )
    return CodeSnapshot(scope, files, skipped)
}

/** Reads a single source file into a fixed one-file [CodeSnapshot]. */
internal suspend fun loadSingleFileSnapshot(
    project: Project,
    file: VirtualFile,
): CodeSnapshot {
    val roots = ProjectPaths.rootPathsSuspending(project)
    val reviewPath = ProjectPaths.relativeToRoots(file.path, roots)
    val loader = CodeReviewLoader(project)
    val limits = CodeLimits()
    val files = mutableListOf<CodeFile>()
    val skipped = mutableListOf<SkippedFile>()
    when (val result = loader.loadFile(reviewPath, file, limits)) {
        is CodeReviewLoader.LoadResult.Loaded -> files += result.file
        is CodeReviewLoader.LoadResult.Skipped -> skipped += SkippedFile(reviewPath, result.reason)
    }
    val scope = CodeScope(reviewPath, file.path, entry = false, filePaths = listOf(reviewPath), label = file.name)
    return CodeSnapshot(scope, files, skipped)
}

/** Loads all eligible files under [directory] using the standard Code Review scope rules. */
internal suspend fun loadDirectorySnapshot(
    project: Project,
    directory: VirtualFile,
): CodeSnapshot {
    val scope = readAction { codeScope(project, directory) }
    return CodeReviewLoader(project).load(scope, previous = null)
}

/** Loads a scoped snapshot in the background and opens Topics, Deep Topics, Atoms, or Constructs in a frozen Code Review tab. */
@Service(Service.Level.PROJECT)
internal class ScopedReviewOpener(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    fun open(
        title: String,
        view: ScopedReviewView,
        load: suspend () -> CodeSnapshot?,
    ) {
        scope.launch(Dispatchers.EDT) {
            try {
                val snapshot = withBackgroundProgress(project, title) { load() } ?: return@launch
                if (project.isDisposed) return@launch
                if (snapshot.skipped.isNotEmpty()) {
                    val details = snapshot.skipped.joinToString(limit = 5) { "${it.path} (${it.reason.label})" }
                    notifyWorkbench(
                        project,
                        title,
                        InsightBundle.message("scoped.review.skipped", details),
                        NotificationType.WARNING,
                        WORKBENCH_NOTIFICATION_GROUP,
                    )
                }
                if (snapshot.files.isEmpty()) {
                    StatusBar.Info.set(InsightBundle.message("scoped.review.empty"), project)
                    return@launch
                }
                withCodeReviewPanel(project) { panel ->
                    if (project.isDisposed) return@withCodeReviewPanel
                    val review = panel.scopedReview(snapshot, title) ?: return@withCodeReviewPanel
                    scope.launch(Dispatchers.EDT) {
                        review.awaitInitialSnapshot()
                        if (!project.isDisposed && !review.isDisposed) {
                            when (view) {
                                ScopedReviewView.TOPICS -> review.openTopics()
                                ScopedReviewView.DEEP_TOPICS -> review.openDeepTopics()
                                ScopedReviewView.ATOMS -> review.openAtoms()
                                ScopedReviewView.ERROR_HANDLING -> review.openErrorHandling()
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException || e is ControlFlowException || e is VirtualMachineError) throw e
                LOG.warn("Could not open scoped review '$title' in $view", e)
                if (!project.isDisposed) {
                    StatusBar.Info.set(
                        InsightBundle.message("scoped.review.failed", title, e.message ?: e.javaClass.simpleName),
                        project,
                    )
                }
            }
        }
    }

    companion object {
        private val LOG = logger<ScopedReviewOpener>()
    }
}
