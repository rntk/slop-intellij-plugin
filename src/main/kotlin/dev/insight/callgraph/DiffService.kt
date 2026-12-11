package dev.insight.callgraph

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import dev.insight.graph.CallGraphResult
import dev.insight.graph.SymbolKind
import kotlinx.coroutines.CancellationException

/** Computes line-level differences using the IDE's comparison engine. */
object DiffService {
    private val LOG = logger<DiffService>()

    /**
     * Lets the comparator observe the caller's cancellation: the running coroutine's job (the thread context is
     * propagated without `blockingContext` since 2024.2) or a legacy progress indicator, through [ProgressManager.checkCanceled].
     * Platform comparisons check it in their loops, so cancelling a load interrupts a large comparison.
     */
    private class CallerCancellationIndicator : ProgressIndicator by DumbProgressIndicator.INSTANCE {
        override fun checkCanceled() = ProgressManager.checkCanceled()
    }

    /**
     * Changed regions between two texts, from the IDE's line comparison. Too large files count as entirely changed.
     * Throws a cancellation exception when the calling coroutine or progress is cancelled during the comparison.
     */
    fun lineChanges(
        before: CharSequence,
        after: CharSequence,
    ): List<LineChange> =
        try {
            ComparisonManager
                .getInstance()
                .compareLines(before, after, ComparisonPolicy.DEFAULT, CallerCancellationIndicator())
                .map { LineChange(it.startLine1, it.endLine1, it.startLine2, it.endLine2) }
        } catch (e: Throwable) {
            if (e is ControlFlowException || e is CancellationException || e is VirtualMachineError) throw e
            LOG.warn("Line comparison failed; treating the file as entirely changed", e)
            listOf(LineChange(0, lineCount(before), 0, lineCount(after)))
        }
}

/** Symbols in [paths] with their 1-based inclusive lines. Locals are left out: calls are attributed to their owners. Read action only. */
internal fun nodeLineRanges(
    project: Project,
    built: CallGraphResult,
    paths: Set<String>,
): Map<Int, Pair<String, IntRange>> {
    if (paths.isEmpty()) return emptyMap()
    val documents = PsiDocumentManager.getInstance(project)
    val ranges = HashMap<Int, Pair<String, IntRange>>()
    for (node in built.graph.nodes) {
        ProgressManager.checkCanceled()
        val path = node.filePath ?: continue
        if (path !in paths || node.kind == SymbolKind.VARIABLE || node.kind == SymbolKind.PARAMETER) continue
        val element = built.pointers.getOrNull(node.id)?.element ?: continue
        val file = element.containingFile ?: continue
        val document = documents.getDocument(file) ?: continue
        val range = element.textRange ?: continue
        ranges[node.id] = path to lineRangeOf(range.startOffset, range.endOffset, document.textLength, document::getLineNumber)
    }
    return ranges
}
