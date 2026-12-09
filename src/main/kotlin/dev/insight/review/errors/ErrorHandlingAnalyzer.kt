package dev.insight.review.errors

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import dev.insight.callgraph.CallGraphAnalyzer
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ui.LineSide
import dev.insight.review.ui.patchLines

/**
 * Deterministic PSI-based scanner for code constructs (error handling, control flow, resources, concurrency, comments) across Code Review and Diff Review files.
 * Each file is parsed/read inside its own `smartReadAction` so write actions never stall.
 */
internal class ErrorHandlingAnalyzer(
    private val project: Project,
) {
    private val supports: List<ErrorHandlingLanguageSupport>
        get() = ErrorHandlingLanguageSupport.EP_NAME.extensionList

    suspend fun analyze(
        files: List<ReviewSource>,
        checkCanceled: () -> Unit = {},
    ): ErrorHandlingReport {
        val results = ArrayList<FileErrorHandling>(files.size)
        var unsupported = 0
        for (source in files) {
            checkCanceled()
            val analyzed = smartReadAction(project) { analyzeFile(source) }
            if (analyzed.skippedReason == UNSUPPORTED_LANGUAGE_REASON) {
                unsupported++
            }
            results += analyzed
        }
        return ErrorHandlingReport(
            files = results,
            totalFilesScanned = files.size,
            unsupportedFiles = unsupported,
        )
    }

    internal fun analyzeFile(source: ReviewSource): FileErrorHandling {
        fun skipped(reason: String) = FileErrorHandling(source.path, source.absolutePath, emptyList(), skippedReason = reason)

        val target = resolveTarget(source) ?: return skipped("Content unavailable or empty")
        if (target.text.length > MAX_TEXT) return skipped("Not analyzed: over the 1 MB size limit")

        val fileName = target.path.substringAfterLast('/')
        val fileType =
            FileTypeManager.getInstance().getFileTypeByFileName(fileName) as? LanguageFileType
                ?: return skipped("Not source code")

        val psiFile = findOrParsePsi(target.path, source.absolutePath, fileType, target.text, target.side)
        val support = supports.firstOrNull { it.supportsFile(psiFile) }
        val rawRanges = support?.findErrorHandling(psiFile).orEmpty() + findComments(psiFile)
        val tagged =
            rawRanges.map { range ->
                val inDiff =
                    when {
                        !target.isDiff -> false
                        target.side == ErrorHandlingSide.BEFORE -> true
                        else -> (range.startLine..range.endLine).any { it in target.changedAfterLines }
                    }
                range.copy(side = target.side, inDiff = inDiff)
            }
        return FileErrorHandling(
            path = source.path,
            absolutePath = source.absolutePath,
            ranges = deduplicateAndSort(tagged),
            skippedReason = if (support == null) UNSUPPORTED_LANGUAGE_REASON else null,
        )
    }

    private fun findOrParsePsi(
        path: String,
        absolutePath: String,
        fileType: LanguageFileType,
        text: String,
        side: ErrorHandlingSide,
    ): PsiFile {
        if (side == ErrorHandlingSide.AFTER && absolutePath.isNotEmpty()) {
            val live =
                LocalFileSystem
                    .getInstance()
                    .findFileByPath(absolutePath)
                    ?.let { PsiManager.getInstance(project).findFile(it) }
                    // textMatches compares against the PSI tree without building the full file text.
                    ?.takeIf { it.textMatches(text) && CallGraphAnalyzer.isInProject(project, it) }
            if (live != null) return live
        }
        return PsiFileFactory.getInstance(project).createFileFromText(path.substringAfterLast('/'), fileType, text)
    }

    private data class AnalysisTarget(
        val path: String,
        val text: String,
        val side: ErrorHandlingSide,
        val isDiff: Boolean,
        val changedAfterLines: Set<Int>,
    )

    private fun resolveTarget(source: ReviewSource): AnalysisTarget? {
        if (source is PatchSource) {
            val before = source.before
            val after = source.after
            return if (after.isNullOrEmpty() && !before.isNullOrEmpty()) {
                AnalysisTarget(
                    path = source.previousPath ?: source.path,
                    text = before,
                    side = ErrorHandlingSide.BEFORE,
                    isDiff = true,
                    changedAfterLines = emptySet(),
                )
            } else if (!after.isNullOrEmpty()) {
                val changed =
                    patchLines(source.patch)
                        .filter { it.side == LineSide.AFTER && it.marker == '+' }
                        .mapTo(HashSet()) { it.number }
                AnalysisTarget(
                    path = source.path,
                    text = after,
                    side = ErrorHandlingSide.AFTER,
                    isDiff = true,
                    changedAfterLines = changed,
                )
            } else {
                null
            }
        }
        val text = source.text?.takeIf { it.isNotEmpty() } ?: return null
        return AnalysisTarget(
            path = source.path,
            text = text,
            side = ErrorHandlingSide.AFTER,
            isDiff = false,
            changedAfterLines = emptySet(),
        )
    }

    companion object {
        const val MAX_TEXT = 1_000_000
        const val UNSUPPORTED_LANGUAGE_REASON = "No construct analysis for this language"
    }
}
