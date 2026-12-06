package dev.insight.canvas

import com.intellij.testFramework.PlatformTestUtil
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.awt.Container

internal fun relayout(container: Container) {
    container.doLayout()
    container.components.filterIsInstance<Container>().forEach(::relayout)
}

internal fun <T> runInCanvasBackground(block: suspend () -> T): T {
    val task = CoroutineScope(Dispatchers.Default).async { runCatching { block() } }
    try {
        PlatformTestUtil.waitWithEventsDispatching("Canvas work should finish", { task.isCompleted }, 30)
        return runBlockingWithTimeout { task.await() }.getOrThrow()
    } finally {
        task.cancel()
    }
}
