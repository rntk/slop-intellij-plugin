package dev.insight.review.ui

import dev.insight.codereview.CodeReviewState
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructResult
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructsControllerTest {
    private val state = CodeReviewState().apply { update(codeSnapshot(codeFile("a.kt", "fun a() = 1\n"))) }
    private val scans = mutableListOf<CompletableDeferred<ConstructReport>>()
    private val scannedPaths = mutableListOf<List<String>>()
    private val shown = mutableListOf<ConstructResult?>()
    private var disposed = false

    private suspend fun scan(files: List<ReviewSource>): ConstructReport {
        scannedPaths += files.map { it.path }
        return CompletableDeferred<ConstructReport>().also { scans += it }.await()
    }

    private fun report(files: Int) = ConstructReport(emptyList(), files, 0)

    private fun test(block: suspend (ConstructsController) -> Unit) =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                block(ConstructsController(scope, state, false, { disposed }, ::scan) { shown += it?.result })
            } finally {
                scope.cancel()
            }
        }

    private suspend fun settle() = repeat(5) { yield() }

    @Test fun `a hidden page scans nothing, a shown one scans each revision once`() =
        test { constructs ->
            assertNull(constructs.card())
            settle()
            assertTrue(scans.isEmpty())

            state.show(CanvasTabKey.Constructs)
            assertEquals(ConstructResult.Loading, constructs.card()?.result)
            constructs.card()
            constructs.analyze()
            settle()
            assertEquals(listOf(listOf("a.kt")), scannedPaths)
            assertTrue(constructs.stats().isEmpty())

            scans.single().complete(report(1))
            settle()
            assertEquals(listOf<ConstructResult?>(ConstructResult.Ready(report(1))), shown)
            assertEquals(ConstructResult.Ready(report(1)), constructs.card()?.result)
            assertEquals(2, constructs.stats().size)
            constructs.analyze()
            settle()
            assertEquals(1, scans.size)
        }

    @Test fun `a new revision replaces the running scan`() =
        test { constructs ->
            state.show(CanvasTabKey.Constructs)
            constructs.analyze()
            settle()
            state.update(codeSnapshot(codeFile("b.kt", "fun b() = 1\n")))
            constructs.card()
            settle()
            assertEquals(listOf(listOf("a.kt"), listOf("b.kt")), scannedPaths)

            scans[0].complete(report(1))
            settle()
            assertTrue(shown.isEmpty())
            scans[1].complete(report(2))
            settle()
            assertEquals(listOf<ConstructResult?>(ConstructResult.Ready(report(2))), shown)
        }

    @Test fun `nothing is scanned while the source refreshes`() =
        test { constructs ->
            state.show(CanvasTabKey.Constructs)
            state.refreshing = true
            assertEquals(ConstructResult.Loading, constructs.card()?.result)
            constructs.analyze()
            settle()
            assertTrue(scans.isEmpty())
        }

    @Test fun `a failed scan and one cancelled from its progress say so and are not retried`() =
        test { constructs ->
            state.show(CanvasTabKey.Constructs)
            constructs.analyze()
            settle()
            scans[0].completeExceptionally(IllegalStateException("boom"))
            settle()
            assertEquals(ConstructResult.Failed("boom"), constructs.card()?.result)
            assertTrue(constructs.stats().isEmpty())

            state.update(codeSnapshot(codeFile("b.kt", "fun b() = 1\n")))
            constructs.analyze()
            settle()
            scans[1].completeExceptionally(CancellationException("progress"))
            settle()
            assertEquals(ConstructResult.Failed("Construct scan cancelled."), constructs.card()?.result)
            settle()
            assertEquals(2, scans.size)
        }

    @Test fun `a cancelled or disposed review shows no result`() =
        test { constructs ->
            state.show(CanvasTabKey.Constructs)
            constructs.analyze()
            settle()
            constructs.cancel()
            settle()
            assertTrue(shown.isEmpty())

            state.update(codeSnapshot(codeFile("b.kt", "fun b() = 1\n")))
            constructs.analyze()
            settle()
            disposed = true
            scans[1].complete(report(1))
            settle()
            assertTrue(shown.isEmpty())
        }
}
