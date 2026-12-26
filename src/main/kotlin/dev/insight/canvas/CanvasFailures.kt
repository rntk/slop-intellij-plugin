package dev.insight.canvas

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException

/** What a canvas status line gives as the reason of a failure. */
internal val Throwable.reason: String get() = message ?: javaClass.simpleName

/**
 * Runs [work]; when it fails, logs [warning] with the failure and passes its [reason] to [onFailure]. A cancellation is
 * no failure, so it is rethrown.
 */
internal inline fun reportingFailure(
    log: Logger,
    warning: String,
    onFailure: (reason: String) -> Unit,
    work: () -> Unit,
) {
    try {
        work()
    } catch (e: Throwable) {
        if (e is CancellationException || e is ControlFlowException) throw e
        log.warn(warning, e)
        onFailure(e.reason)
    }
}
