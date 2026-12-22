package dev.insight.callgraph

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.util.concurrent.CancellationException

/** Line changes from the IDE's line comparison, as computed by [DiffService.lineChanges]. */
@Suppress("ktlint:standard:function-naming")
class LineChangesTest : BasePlatformTestCase() {
    private val before = (1..20).joinToString("\n", postfix = "\n") { "line $it" }

    fun `test modified line maps to its line change`() {
        val after = before.replace("line 8\n", "line 8 changed\n")
        assertEquals(listOf(LineChange(7, 8, 7, 8)), DiffService.lineChanges(before, after))
    }

    fun `test insertion and deletion`() {
        val after = before.replace("line 3\n", "line 3\nnew a\nnew b\n").replace("line 15\nline 16\n", "")
        assertEquals(
            listOf(
                LineChange(3, 3, 3, 5),
                LineChange(14, 16, 16, 16),
            ),
            DiffService.lineChanges(before, after),
        )
    }

    fun `test identical texts have no changes`() {
        assertEquals(emptyList<LineChange>(), DiffService.lineChanges(before, before))
    }

    fun `test a cancelled coroutine interrupts the comparison`() =
        runBlockingWithTimeout {
            val large = (1..5_000).joinToString("\n", postfix = "\n") { "line $it" }
            val changed = (1..5_000).joinToString("\n", postfix = "\n") { if (it % 3 == 0) "changed $it" else "line $it" }
            var outcome: Result<List<LineChange>>? = null
            launch(Dispatchers.Default) {
                // No suspension point follows, so only the comparison's own checks can observe this.
                coroutineContext.job.cancel()
                outcome = runCatching { DiffService.lineChanges(large, changed) }
            }.join()
            val failure = outcome!!.exceptionOrNull()
            assertTrue("Expected cancellation, got $outcome", failure is CancellationException || failure is ProcessCanceledException)
        }
}
