package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricTrendControllerTest {
    private class Load(
        val repository: String,
        val range: String,
        val pathSpecs: List<String>,
        val progress: suspend (Int, Int) -> Unit,
    ) {
        val result = CompletableDeferred<MetricTrend>()
    }

    // Unconfined: a load runs up to its next pending deferred inside the call that starts or completes it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var state: MetricTrendResult = MetricTrendResult.Idle
    private val rendered = mutableListOf<MetricTrendResult>()
    private val loads = mutableListOf<Load>()
    private var repository: String? = "/repo"
    private var captured = "first"
    private var commitDiff: () -> List<ReviewFile> = { emptyList() }
    private val requests = mutableListOf<ReviewDiffRequest>()
    private val opened = mutableListOf<List<ReviewFile>>()
    private val notifications = mutableListOf<Pair<String, String>>()
    private var repositoryGate = CompletableDeferred(Unit)

    private val controller =
        MetricTrendController(
            scope = scope,
            ui = Dispatchers.Unconfined,
            trend = { state },
            setTrend = { state = it },
            render = { rendered += state },
            resolveRepository = {
                repositoryGate.await()
                repository
            },
            loadTrend = { repo, range, pathSpecs, onProgress ->
                val load = Load(repo, range, pathSpecs, onProgress)
                loads += load
                // Ignores cancellation, so a superseded or disposed load still delivers its late result.
                withContext(NonCancellable) { load.result.await() }
            },
            loadCommitDiff = {
                requests += it
                commitDiff()
            },
            openDiff = { opened += it },
            notifyFailure = { title, text -> notifications += title to text },
            capturePathSpecs = {
                val atStart = captured
                val pathSpecs = { repo: String -> listOf(repo, atStart) }
                pathSpecs
            },
        )

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun loadsTheTrimmedRange() {
        controller.load("  HEAD~2..HEAD ")

        assertEquals(MetricTrendResult.Loading("HEAD~2..HEAD"), state)
        assertEquals(listOf(state), rendered)
        assertEquals("/repo", loads.single().repository)
        assertEquals("HEAD~2..HEAD", loads.single().range)

        loads.single().result.complete(trend("HEAD~2..HEAD"))

        assertEquals(MetricTrendResult.Ready(trend("HEAD~2..HEAD")), state)
        assertEquals(state, rendered.last())
    }

    @Test
    fun publishesProgress() {
        controller.load("a..b")

        runBlockingWithTimeout { loads.single().progress(1, 3) }

        assertEquals(MetricTrendResult.Loading("a..b", 1, 3), state)
        assertEquals(state, rendered.last())
    }

    @Test
    fun reportsFailures() {
        controller.load("a..b")
        loads.single().result.completeExceptionally(IllegalStateException("bad range"))
        assertEquals(MetricTrendResult.Failed("a..b", "bad range"), state)

        controller.load("c..d")
        loads.last().result.completeExceptionally(IllegalStateException())
        assertEquals(MetricTrendResult.Failed("c..d", "IllegalStateException"), state)

        repository = null
        controller.load("e..f")
        assertEquals(MetricTrendResult.Failed("e..f", "No Git repository found in this project."), state)
        assertEquals(state, rendered.last())
    }

    @Test
    fun aNewerLoadSupersedesAnOlderOne() {
        controller.load("old")
        controller.load("new")
        val (old, new) = loads
        val published = rendered.size

        runBlockingWithTimeout { old.progress(1, 2) }
        old.result.complete(trend("old"))

        assertEquals(MetricTrendResult.Loading("new"), state)
        assertEquals(published, rendered.size)

        new.result.complete(trend("new"))
        assertEquals(MetricTrendResult.Ready(trend("new")), state)

        runBlockingWithTimeout { new.progress(2, 2) }
        assertEquals(MetricTrendResult.Ready(trend("new")), state)
    }

    @Test
    fun disposeDropsLateProgressAndResults() {
        controller.load("a..b")
        controller.dispose()
        val published = rendered.size

        runBlockingWithTimeout { loads.single().progress(1, 2) }
        loads.single().result.complete(trend("a..b"))
        controller.load("c..d")

        assertEquals(MetricTrendResult.Loading("a..b"), state)
        assertEquals(published, rendered.size)
        assertEquals(1, loads.size)
    }

    @Test
    fun pathFiltersUseTheInputCapturedAtTheStart() {
        repositoryGate = CompletableDeferred()
        controller.load("a..b")
        captured = "later"
        repositoryGate.complete(Unit)

        assertEquals(listOf("/repo", "first"), loads.single().pathSpecs)
    }

    @Test
    fun opensACommitsDiff() {
        val files = listOf(ReviewFile("A.kt", "/repo/A.kt", null, "M", "", "1"))
        commitDiff = { files }
        state = MetricTrendResult.Ready(trend("a..b"))

        controller.openCommit(point())

        assertEquals(listOf(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "abc123^", "abc123")), requests)
        assertEquals(listOf(files), opened)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun ignoresTheBaselinePointAndEmptyDiffs() {
        state = MetricTrendResult.Ready(trend("a..b"))

        controller.openCommit(point(baseline = true))
        assertTrue(requests.isEmpty())

        controller.openCommit(point())
        assertEquals(1, requests.size)
        assertTrue(opened.isEmpty())
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun notifiesWhenACommitsDiffFails() {
        commitDiff = { throw IllegalStateException("gone") }
        state = MetricTrendResult.Ready(trend("a..b"))

        controller.openCommit(point())

        assertEquals(listOf("Commit diff unavailable" to "Could not open diff for abc: gone"), notifications)
        assertTrue(opened.isEmpty())
    }

    private fun trend(range: String) = MetricTrend(range, "/repo", emptyList(), 0, 0)

    private fun point(baseline: Boolean = false) =
        MetricTrendPoint("abc123", "abc", "Change", "Author", 0L, baseline, emptyMap(), emptyList())
}
