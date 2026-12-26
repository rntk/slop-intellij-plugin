package dev.insight.review.ui

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LOG = logger<SymbolSummaryLoader>()

/** One declaration's summary: the answer remembered for it, and the work that looks it up or writes it. */
internal interface SymbolSummaryAccess {
    /** Identifies the declaration's text; another text has another key. */
    val key: String

    /** The declaration's file, for the log. */
    val path: String

    /** Whether the stored summary was looked up, so [remembered] is up to date. */
    val checked: Boolean
    val remembered: String?

    suspend fun read()

    suspend fun summarize()
}

/** What the preview shows for a declaration: its [summary], or the [status] explaining why there is none. */
internal data class SymbolSummaryState(
    val summary: String?,
    val status: String,
    val pending: Boolean,
    val failed: Boolean,
)

/**
 * Looks up and writes declaration summaries for the open preview in [scope], one request at a time for each declaration.
 * Requests go on when another declaration is shown, but only the one shown now is reported to [finished]. Confined to the
 * thread [scope] dispatches to.
 */
internal class SymbolSummaryLoader(
    private val scope: CoroutineScope,
    /** The message of a failure the reader should see, or null for an unexpected one, which is logged instead. */
    private val failureMessage: (Exception) -> String?,
    private val finished: () -> Unit,
) {
    private var activeKey: String? = null
    private val pending = mutableSetOf<String>()
    private val errors = mutableMapOf<String, String>()

    /** Makes [symbol] the one shown, looking its summary up unless that was done or failed before. */
    fun show(symbol: SymbolSummaryAccess): SymbolSummaryState {
        val key = symbol.key
        activeKey = key
        val error = errors[key]
        if (error == null && !symbol.checked) run(symbol, generate = false)
        val isPending = key in pending
        val status =
            when {
                isPending && symbol.checked -> "Summarizing…"
                isPending -> "Loading summary…"
                error != null -> error
                else -> "No summary available yet."
            }
        return SymbolSummaryState(symbol.remembered, status, isPending, failed = error != null)
    }

    /** No declaration is shown any more. */
    fun hide() {
        activeKey = null
    }

    fun summarize(symbol: SymbolSummaryAccess) = run(symbol, generate = true)

    private fun run(
        symbol: SymbolSummaryAccess,
        generate: Boolean,
    ) {
        val key = symbol.key
        if (!scope.isActive || !pending.add(key)) return
        if (generate) errors.remove(key)
        scope.launch {
            try {
                withContext(Dispatchers.Default) {
                    if (generate) symbol.summarize() else symbol.read()
                }
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                errors[key] = failureMessage(e) ?: "The summary failed. See the IDE log.".also {
                    LOG.warn("Could not load or summarize ${symbol.path}", e)
                }
            } finally {
                pending.remove(key)
                if (isActive && activeKey == key) finished()
            }
        }
    }
}
