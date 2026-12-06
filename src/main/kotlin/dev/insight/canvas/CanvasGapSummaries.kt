package dev.insight.canvas

import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.callgraph.GapSource
import dev.insight.callgraph.GapUnit
import dev.insight.callgraph.StaleSchematicException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Summarizes the gaps in one source snapshot, publishing each result as it arrives. */
internal class CanvasGapSummaries(
    private val read: suspend (GapUnit) -> GapSource,
    private val summarize: suspend (GapSource, GapUnit) -> String?,
    private val isCurrent: () -> Boolean,
    private val publish: (GapSummary) -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    data class Result(
        val failed: Int,
        val problem: String?,
    )

    suspend fun run(
        source: CanvasSource,
        units: List<GapUnit>,
        onProgress: suspend (Int, Int) -> Unit,
    ): Result {
        var failed = 0
        var problem: String? = null
        for ((index, unit) in units.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) break
            onProgress(index, units.size)
            try {
                val input = read(unit)
                if (!isCurrent()) break
                val text = summarize(input, unit)?.trim()?.takeIf { it.isNotEmpty() }
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) break
                val hash = source.gapHash(unit.first, unit.last)
                if (text != null && hash != null) publish(GapSummary(unit.first, unit.last, hash, text))
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                onFailure(e)
                problem = e.message ?: e.javaClass.simpleName
                if (e is StaleSchematicException) {
                    failed += units.size - index
                    break
                }
                failed++
            }
        }
        return Result(failed, problem)
    }
}
