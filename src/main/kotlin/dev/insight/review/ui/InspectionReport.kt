package dev.insight.review.ui

import com.intellij.codeInsight.CodeSmellInfo
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vcs.CodeSmellDetector
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.ui.JBUI
import dev.insight.agent.ProjectSandbox
import dev.insight.core.ProjectPaths
import dev.insight.core.WHITESPACE_RUN
import dev.insight.core.withFractionProgress
import dev.insight.review.ReviewSource
import dev.insight.ui.ProjectUiCoroutineScope
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import kotlin.coroutines.coroutineContext

/** One error or warning, with a 1-based position. */
internal data class InspectionProblem(
    val path: String,
    val line: Int,
    val column: Int,
    val severity: String,
    val message: String,
)

/**
 * Lists problems one per line in the `path:line:column: SEVERITY: message` form compilers use,
 * so a coding agent can act on each line on its own.
 */
internal fun formatInspectionReport(
    scope: String,
    root: String?,
    inspected: Int,
    missing: List<String>,
    withheld: List<String>,
    problems: List<InspectionProblem>,
): String =
    buildString {
        val counts =
            problems
                .groupingBy { it.severity }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .joinToString(", ") { (severity, count) -> plural(count, severity.lowercase()) }
        appendLine("# IntelliJ IDEA inspection results for $scope")
        if (root != null) appendLine("# Paths are relative to $root; positions are 1-based line:column.")
        appendLine("# Inspected ${plural(inspected, "file")}: ${counts.ifEmpty { "no errors or warnings" }}.")
        if (missing.isNotEmpty()) appendLine("# Not inspected (missing from the working tree): ${missing.joinToString(", ")}")
        if (withheld.isNotEmpty()) appendLine("# Not inspected (withheld by the project sandbox): ${withheld.joinToString(", ")}")
        if (problems.isNotEmpty()) appendLine()
        problems.sortedWith(compareBy({ it.path }, { it.line }, { it.column })).forEach {
            appendLine("${it.path}:${it.line}:${it.column}: ${it.severity}: ${it.message.replace(WHITESPACE_RUN, " ").trim()}")
        }
    }

private fun plural(
    count: Int,
    word: String,
) = "$count $word${if (count == 1) "" else "s"}"

/**
 * Runs the IDE's highlighting and local inspections over the working-tree copies of [sources], then lists what they found.
 * Finds, refreshes, and checks the files under cancellable background progress, then returns to the event thread for the
 * platform's modal inspection. Closing the project cancels the project-scoped coroutine.
 */
internal fun inspectReviewFiles(
    project: Project,
    scope: String,
    sources: List<ReviewSource>,
) {
    if (DumbService.isDumb(project)) return notifyIndexing(project)
    project.service<ProjectUiCoroutineScope>().scope.launch {
        val prepared =
            withBackgroundProgress(project, "Preparing inspections", cancellable = true) {
                withContext(Dispatchers.IO) {
                    val found = findWorkingTreeFiles(sources)
                    prepareInspectionFiles(ProjectSandbox(project), found)
                }
            }
        withContext(Dispatchers.EDT) {
            if (project.isDisposed) return@withContext
            if (DumbService.isDumb(project)) return@withContext notifyIndexing(project)
            val (valid, invalid) = prepared.allowed.entries.partition { it.value.isValid && !it.value.isDirectory }
            val virtualFiles = valid.map { it.value }.distinct()
            val missing = prepared.missing + invalid.map { it.key.path }
            if (virtualFiles.isEmpty()) {
                notifyWorkbench(project, "Inspect code", noInspectableFilesMessage(missing.size, prepared.withheld.size))
                return@withContext
            }
            runInspections(project, scope, virtualFiles, missing, prepared.withheld)
        }
    }
}

internal fun noInspectableFilesMessage(
    missing: Int,
    withheld: Int,
): String =
    if (withheld == 0) {
        "None of these files are in the working tree, so there is nothing to inspect."
    } else {
        val missingMessage = if (missing > 0) " ${plural(missing, "file")} missing from the working tree." else ""
        "No files to inspect. ${plural(withheld, "file")} withheld by the project sandbox.$missingMessage"
    }

internal data class PreparedInspectionFiles(
    val allowed: Map<ReviewSource, VirtualFile>,
    val missing: List<String>,
    val withheld: List<String>,
)

/** Checks the refreshed files on the I/O dispatcher before handing them to the modal inspection. */
internal suspend fun prepareInspectionFiles(
    sandbox: ProjectSandbox,
    found: Map<ReviewSource, VirtualFile?>,
): PreparedInspectionFiles {
    val denial = sandbox.locationDenials(fresh = true)
    val allowed = LinkedHashMap<ReviewSource, VirtualFile>()
    val missing = mutableListOf<String>()
    val withheld = mutableListOf<String>()
    for ((source, file) in found) {
        coroutineContext.ensureActive()
        when {
            file == null || !file.isValid || file.isDirectory -> missing += source.path
            denial(file) != null -> withheld += source.path
            else -> allowed[source] = file
        }
    }
    return PreparedInspectionFiles(allowed, missing, withheld)
}

private fun notifyIndexing(project: Project) =
    notifyWorkbench(project, "Inspect code", "Inspections need the project indexes. Try again when indexing finishes.")

/**
 * Uses cached VFS lookups and refreshes the files it finds in synchronous batches, so inspections see current disk
 * content; only paths the VFS hasn't seen are refreshed one by one. Runs off the event thread without a read lock.
 */
internal suspend fun findWorkingTreeFiles(sources: List<ReviewSource>): Map<ReviewSource, VirtualFile?> {
    val files = LocalFileSystem.getInstance()
    val result = LinkedHashMap<ReviewSource, VirtualFile?>()
    withFractionProgress { report ->
        var done = 0
        for (batch in sources.chunked(REFRESH_BATCH)) {
            coroutineContext.ensureActive()
            report("Refreshing files… ($done of ${sources.size})", done.toDouble() / sources.size)
            val paths = batch.associateWith { it.absolutePath.replace('\\', '/') }
            val cached = paths.mapValues { (_, path) -> files.findFileByPath(path) }
            val known = cached.values.filterNotNull().distinct()
            if (known.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, false, false, *known.toTypedArray())
            for (source in batch) {
                val file =
                    cached[source]?.takeIf { it.isValid }
                        ?: run {
                            coroutineContext.ensureActive()
                            files.refreshAndFindFileByPath(paths.getValue(source))
                        }
                result[source] = file?.takeIf { it.isValid && !it.isDirectory }
            }
            done += batch.size
        }
    }
    return result
}

private const val REFRESH_BATCH = 200

/** [smell] as a 1-based report line, its file named relative to [roots]; "?" when the file is unknown. */
internal fun inspectionProblem(
    smell: CodeSmellInfo,
    filePath: String?,
    roots: List<String>,
): InspectionProblem =
    InspectionProblem(
        filePath?.let { ProjectPaths.relativeToRoots(it, roots) } ?: "?",
        smell.startLine + 1,
        smell.startColumn + 1,
        smell.severity.name,
        smell.description,
    )

private fun runInspections(
    project: Project,
    scope: String,
    virtualFiles: List<VirtualFile>,
    missing: List<String>,
    withheld: List<String>,
) {
    // Shows its own cancellable modal progress, so it runs from the event thread. The exception only reports that the
    // user cancelled that modal task, not cancellation of the caller, so it ends the action instead of propagating.
    val smells =
        try {
            CodeSmellDetector.getInstance(project).findCodeSmells(virtualFiles)
        } catch (_: ProcessCanceledException) {
            return
        }
    val roots = ProjectPaths.rootPaths(project)
    val documents = FileDocumentManager.getInstance()
    val problems = smells.map { inspectionProblem(it, documents.getFile(it.document)?.path, roots) }
    val report = formatInspectionReport(scope, roots.firstOrNull(), virtualFiles.size, missing, withheld, problems)
    InspectionReportDialog(project, scope, report).show()
}

/** A read-only plain-text report the reader can select from and copy for an agent. */
private class InspectionReportDialog(
    project: Project,
    scope: String,
    report: String,
) : DialogWrapper(project, false) {
    private val editor: Editor =
        EditorFactory
            .getInstance()
            .let { factory ->
                factory.createViewer(factory.createDocument(report), project)
            }.apply {
                settings.isUseSoftWraps = true
                settings.isLineNumbersShown = false
                settings.isFoldingOutlineShown = false
                component.name = "inspection-report-editor"
            }

    init {
        title = "Inspection Results · $scope"
        setCancelButtonText("Close")
        init()
    }

    override fun createCenterPanel(): JComponent =
        editor.component.apply {
            preferredSize = Dimension(JBUI.scale(820), JBUI.scale(420))
        }

    override fun createActions(): Array<Action> =
        arrayOf(
            object : AbstractAction("Copy") {
                override fun actionPerformed(e: ActionEvent) =
                    CopyPasteManager.getInstance().setContents(StringSelection(editor.document.text))
            },
            cancelAction,
        )

    override fun getDimensionServiceKey(): String = "Insight.InspectionReportDialog"

    override fun getPreferredFocusedComponent(): JComponent = editor.contentComponent

    override fun dispose() {
        if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
        super.dispose()
    }
}
