package dev.insight.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Launches [block] so that it is entered even when the job is cancelled before it first runs, or the scope already was; a
 * plain launch then skips the block with its `finally`, and the owner never hears that the work ended. [block] should call
 * `ensureActive()` first inside its `try`, so that a job cancelled by then does no work but still cleans up.
 *
 * [known] receives the job once, before [block] runs, even when the scope runs it at once. Call this on the thread to which
 * the scope dispatches.
 */
@OptIn(DelicateCoroutinesApi::class)
internal fun CoroutineScope.launchEntered(
    known: (Job) -> Unit = {},
    block: suspend CoroutineScope.() -> Unit,
): Job {
    var told = false

    fun tell(job: Job) {
        if (told) return
        told = true
        known(job)
    }
    val launched =
        launch(start = CoroutineStart.ATOMIC) {
            tell(coroutineContext.job)
            block()
        }
    tell(launched)
    return launched
}
