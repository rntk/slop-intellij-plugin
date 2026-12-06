package dev.insight.callgraph

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.util.concurrent.CancellationException

/** [DiffService.lineChanges] observes the calling coroutine's cancellation inside the platform comparison. */
@Suppress("ktlint:standard:function-naming")
class LineChangesCancellationTest : BasePlatformTestCase() {
    private val before = (1..5_000).joinToString("\n", postfix = "\n") { "line $it" }
    private val after = (1..5_000).joinToString("\n", postfix = "\n") { if (it % 3 == 0) "changed $it" else "line $it" }

    fun `test a cancelled coroutine interrupts the comparison`() =
        runBlockingWithTimeout {
            var outcome: Result<List<LineChange>>? = null
            launch(Dispatchers.Default) {
                // No suspension point follows, so only the comparison's own checks can observe this.
                coroutineContext.job.cancel()
                outcome = runCatching { DiffService.lineChanges(before, after) }
            }.join()
            val failure = outcome!!.exceptionOrNull()
            assertTrue("Expected cancellation, got $outcome", failure is CancellationException || failure is ProcessCanceledException)
        }

    fun `test an active coroutine compares as before`() =
        runBlockingWithTimeout {
            var changes: List<LineChange>? = null
            launch(Dispatchers.Default) { changes = DiffService.lineChanges(before, after) }.join()
            assertEquals(5_000 / 3, changes!!.sumOf { it.end2 - it.start2 })
        }
}
