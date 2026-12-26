package dev.insight.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * An analysis of one input at a time, such as the counts of the current snapshot, that a view may ask for on every redraw:
 * asking again for the key being computed joins that job, and another key replaces it.
 *
 * Confined to one thread, to which [scope] must dispatch; only [compute] runs elsewhere, in [worker].
 */
internal class KeyedJob<K : Any, R>(
    private val scope: CoroutineScope,
    /** Whether two keys ask for the same work; large inputs are best compared by identity. */
    private val sameKey: (K, K) -> Boolean,
    private val compute: suspend (K) -> R,
    /** Receives each result that was not cancelled; the key is already forgotten, so it may [request] again. */
    private val deliver: (K, R) -> Unit,
    /** Whether a key whose job ended without a result, by a failure or an outside cancellation, is computed when asked for again. */
    private val retryUndelivered: Boolean = true,
    private val worker: CoroutineContext = Dispatchers.Default,
) {
    private var job: Job? = null
    private var pending: K? = null

    /** Computes [key], unless its job is already running. */
    fun request(key: K) {
        if (isPending(key) && (job?.isActive == true || !retryUndelivered)) return
        job?.cancel()
        pending = key
        job =
            scope.launch {
                // A job cancelled meanwhile throws here, so a replaced or abandoned result is never delivered.
                val result = withContext(worker) { compute(key) }
                if (isPending(key)) pending = null
                deliver(key, result)
            }
    }

    /** Cancels the job and forgets its key. */
    fun cancel() {
        job?.cancel()
        job = null
        pending = null
    }

    private fun isPending(key: K): Boolean = pending?.let { sameKey(it, key) } == true
}
