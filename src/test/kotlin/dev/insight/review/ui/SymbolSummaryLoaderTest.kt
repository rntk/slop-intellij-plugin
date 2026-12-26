package dev.insight.review.ui

import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolSummaryLoaderTest {
    private class FakeSymbol(
        override val key: String,
        stored: String? = null,
    ) : SymbolSummaryAccess {
        override val path = "src/A.kt"
        val stored = CompletableDeferred<String?>().apply { complete(stored) }
        val written = CompletableDeferred<String>()

        @Volatile override var checked = false

        @Volatile override var remembered: String? = null
        var reads = 0
        var writes = 0

        override suspend fun read() {
            reads++
            remembered = stored.await()
            checked = true
        }

        override suspend fun summarize() {
            writes++
            remembered = written.await()
        }
    }

    private class KnownFailure : Exception("Too long")

    private var finished = 0

    private fun test(block: suspend (SymbolSummaryLoader, CoroutineScope) -> Unit) =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            try {
                block(SymbolSummaryLoader(scope, { (it as? KnownFailure)?.message }) { finished++ }, scope)
            } finally {
                scope.cancel()
            }
        }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(5)
    }

    @Test fun `a stored summary is looked up once and then shown`() =
        test { loader, _ ->
            val symbol = FakeSymbol("a", stored = "Adds numbers.")
            assertEquals(SymbolSummaryState(null, "Loading summary…", pending = true, failed = false), loader.show(symbol))
            loader.show(symbol)
            until { finished == 1 }

            assertEquals("Adds numbers.", loader.show(symbol).summary)
            assertEquals(1, symbol.reads)
        }

    @Test fun `a summary is written once however often it is asked for`() =
        test { loader, _ ->
            val symbol = FakeSymbol("a").apply { checked = true }
            assertEquals("No summary available yet.", loader.show(symbol).status)
            loader.summarize(symbol)
            loader.summarize(symbol)
            assertEquals("Summarizing…", loader.show(symbol).status)
            symbol.written.complete("Written.")
            until { finished == 1 }

            assertEquals(1, symbol.writes)
            assertEquals(SymbolSummaryState("Written.", "No summary available yet.", pending = false, failed = false), loader.show(symbol))
        }

    @Test fun `a failure shows its message until the summary is asked for again`() =
        test { loader, _ ->
            val symbol = FakeSymbol("a").apply { checked = true }
            symbol.written.completeExceptionally(KnownFailure())
            loader.show(symbol)
            loader.summarize(symbol)
            until { finished == 1 }
            assertEquals(SymbolSummaryState(null, "Too long", pending = false, failed = true), loader.show(symbol))

            loader.summarize(symbol)
            assertFalse(loader.show(symbol).failed)
        }

    @Test fun `only the declaration shown now is reported`() =
        test { loader, _ ->
            val first = FakeSymbol("a").apply { checked = true }
            val second = FakeSymbol("b").apply { checked = true }
            loader.show(first)
            loader.summarize(first)
            loader.show(second)
            first.written.complete("First.")
            until { first.remembered != null }
            delay(20)
            assertEquals(0, finished)
            assertEquals("First.", loader.show(first).summary)

            loader.summarize(second)
            loader.show(second)
            loader.hide()
            second.written.complete("Second.")
            until { second.remembered != null }
            delay(20)
            assertEquals(0, finished)
        }

    @Test fun `a closed scope reports nothing and starts nothing`() =
        test { loader, scope ->
            val symbol = FakeSymbol("a").apply { checked = true }
            loader.show(symbol)
            loader.summarize(symbol)
            until { symbol.writes == 1 }
            scope.cancel()
            delay(20)
            assertEquals(0, finished)

            val other = FakeSymbol("b")
            loader.show(other)
            delay(20)
            assertEquals(0, other.reads)
            assertNull(other.remembered)
            assertTrue(!other.checked)
        }
}
