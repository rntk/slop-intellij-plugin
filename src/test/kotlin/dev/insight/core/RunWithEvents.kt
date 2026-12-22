package dev.insight.core

import com.intellij.openapi.application.EDT
import com.intellij.testFramework.PlatformTestUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Runs [action] on the EDT while pumping its events, which blocking the thread would deadlock. */
internal fun runWithEvents(action: suspend () -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    var failure: Throwable? = null
    val job =
        scope.launch {
            try {
                action()
            } catch (e: Throwable) {
                failure = e
            }
        }
    try {
        PlatformTestUtil.waitWithEventsDispatching("Test action should finish", { job.isCompleted }, 15)
        failure?.let { throw it }
    } finally {
        scope.cancel()
    }
}
