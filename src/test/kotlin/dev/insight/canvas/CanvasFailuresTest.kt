package dev.insight.canvas

import com.intellij.openapi.diagnostic.DefaultLogger
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CanvasFailuresTest {
    private val warnings = mutableListOf<Pair<String, Throwable?>>()
    private val reasons = mutableListOf<String>()
    private val log =
        object : DefaultLogger("canvas") {
            override fun warn(
                message: String?,
                t: Throwable?,
            ) {
                warnings += message.orEmpty() to t
            }
        }

    @Test
    fun `a failure is logged and reported by its message, or its type without one`() {
        val failure = IllegalStateException("No file.")
        reportingFailure(log, "Unable to open", reasons::add) { throw failure }
        reportingFailure(log, "Unable to open", reasons::add) { throw IllegalStateException() }
        reportingFailure(log, "Unable to open", reasons::add) {}

        assertEquals(listOf("No file.", "IllegalStateException"), reasons)
        assertEquals(listOf("Unable to open", "Unable to open"), warnings.map { it.first })
        assertSame(failure, warnings.first().second)
    }

    @Test
    fun `a cancellation is neither logged nor reported`() {
        assertThrows(CancellationException::class.java) {
            reportingFailure(log, "Unable to open", reasons::add) { throw CancellationException("Closed") }
        }
        assertThrows(ProcessCanceledException::class.java) {
            reportingFailure(log, "Unable to open", reasons::add) { throw ProcessCanceledException() }
        }
        assertEquals(emptyList<String>(), reasons)
        assertEquals(0, warnings.size)
    }
}
