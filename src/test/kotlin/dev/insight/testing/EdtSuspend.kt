package dev.insight.testing

import com.intellij.openapi.application.EDT
import com.intellij.testFramework.PlatformTestUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel

/** The result of [block], run on the EDT of a platform test that keeps dispatching events until it completes. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun <T> awaitOnEdt(block: suspend () -> T): T {
    val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    try {
        val result = coroutines.async { block() }
        PlatformTestUtil.waitWithEventsDispatching("Suspending call should finish", { result.isCompleted }, 20)
        return result.getCompleted()
    } finally {
        coroutines.cancel()
    }
}
