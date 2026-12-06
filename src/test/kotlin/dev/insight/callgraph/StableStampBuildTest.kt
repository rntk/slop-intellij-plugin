package dev.insight.callgraph

import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test

class StableStampBuildTest {
    @Test
    fun `a build without edits is returned with its stamp`() =
        runBlockingWithTimeout {
            var builds = 0
            val result = buildAtStableStamp({ 7L }, pause = { fail("no pause expected") }) { ++builds }
            assertEquals(7L to 1, result)
        }

    @Test
    fun `a build interrupted by edits is discarded and retried after the edits settle`() =
        runBlockingWithTimeout {
            var stamp = 0L
            val events = mutableListOf<String>()
            // The first build sees an edit; then two pauses still see typing before the code stays unchanged.
            val typing = ArrayDeque(listOf(true, true, false))
            val result =
                buildAtStableStamp({ stamp }, pause = {
                    events += "pause"
                    if (typing.removeFirst()) stamp++
                }, retrying = { events += "retry" }) {
                    events += "build@$stamp"
                    if (events.size == 1) stamp++
                    "graph@$stamp"
                }
            assertEquals(3L to "graph@3", result)
            assertEquals(listOf("build@0", "retry", "pause", "pause", "pause", "build@3"), events)
        }

    @Test
    fun `cancellation while waiting for edits to settle stops the retry`() {
        var stamp = 0L
        var builds = 0
        assertThrows(CancellationException::class.java) {
            runBlockingWithTimeout {
                buildAtStableStamp({ stamp }, pause = {
                    currentCoroutineContext()[Job]!!.cancel()
                    kotlinx.coroutines.yield()
                }) {
                    builds++
                    stamp++
                }
            }
        }
        assertEquals(1, builds)
    }

    @Test
    fun `continuous edits end the retries with a stale result instead of waiting forever`() =
        runBlockingWithTimeout {
            var stamp = 0L
            var builds = 0
            // Every build sees an edit, but the pauses between builds see the code settle.
            val result =
                buildAtStableStamp({ stamp }, pause = {}, attempts = 3) {
                    builds++
                    stamp++
                    builds
                }
            assertEquals(3, builds)
            // The stamp from before the last build no longer matches, so a cache keyed on it rebuilds.
            assertEquals(2L to 3, result)
            assertNotEquals(stamp, result.first)
        }
}
