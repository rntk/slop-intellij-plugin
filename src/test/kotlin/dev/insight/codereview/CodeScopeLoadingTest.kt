package dev.insight.codereview

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeScopeListing
import dev.insight.model.CodeSnapshot
import dev.insight.review.ReviewPipeline
import dev.insight.review.ui.ReviewSourceLoader
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.ActionEvent
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode

class CodeScopeLoadingTest {
    private class Load(
        val scope: CodeScope,
        val previous: CodeSnapshot?,
        val showProgress: Boolean,
    ) {
        val result = CompletableDeferred<CodeSnapshot>()
    }

    private class FakeReader : CodeScopeReader {
        val loads = mutableListOf<Load>()
        var listing: suspend (CodeScope) -> CodeScopeListing = { CodeScopeListing(it, listOf("${it.path}/x.kt")) }

        override suspend fun list(
            scope: CodeScope,
            known: CodeSnapshot?,
        ) = listing(scope)

        override suspend fun load(
            scope: CodeScope,
            previous: CodeSnapshot?,
            showProgress: Boolean,
        ): CodeSnapshot = Load(scope, previous, showProgress).also { loads += it }.result.await()
    }

    private class FakeReview : CodeScopeReview {
        override var refreshing = true
        override var sourceLoader: ReviewSourceLoader? = null
        var reviewed: CodeSnapshot? = null
        val scheduled = mutableListOf<ReviewPipeline>()

        /** What happened to the view and the wall that wait for a load, in order. */
        val waiting = mutableListOf<String>()

        override fun shows(loaded: CodeSnapshot) = !refreshing && reviewed == loaded

        override fun invalidate(stop: Boolean) {
            refreshing = true
        }

        override fun update(loaded: CodeSnapshot): Int {
            reviewed = loaded
            refreshing = false
            sourceLoader = null
            return 0
        }

        override suspend fun preload(loaded: CodeSnapshot) = Unit

        override fun initialize(
            loaded: CodeSnapshot,
            apply: () -> Unit,
        ) = apply()

        override fun schedule(pipelines: Set<ReviewPipeline>) {
            scheduled += pipelines
        }

        override fun dropScheduledPipelines() = scheduled.clear()

        override fun openViewAfterLoad() {
            waiting += "open view"
        }

        override fun dropViewAfterLoad() {
            waiting += "drop view"
        }

        override fun openWall(
            loaded: CodeSnapshot,
            target: VirtualFile,
        ) {
            waiting += "wall ${target.name}"
        }

        override fun sourceLoadChanged() = Unit
    }

    private class FakeDisplay : CodeScopeDisplay {
        var status = ""
        var toolTip: String? = null
        var loading = false
        var listed: CodeScopeListing? = null
        var loaded: CodeSnapshot? = null

        override fun showScope(scope: CodeScope) = Unit

        override fun showStatus(
            text: String,
            toolTip: String?,
        ) {
            status = text
            if (toolTip != null) this.toolTip = toolTip
        }

        override fun showLoading(loading: Boolean) {
            this.loading = loading
        }

        override fun showListing(
            listed: CodeScopeListing,
            files: DefaultMutableTreeNode,
        ) {
            this.listed = listed
        }

        override fun showLoaded(
            loaded: CodeSnapshot,
            files: DefaultMutableTreeNode,
            removedNotes: Int,
        ) {
            this.loaded = loaded
        }

        override fun updateControls() = Unit
    }

    private class Fixture(
        scope: CoroutineScope,
    ) {
        val reader = FakeReader()
        val review = FakeReview()
        val display = FakeDisplay()
        private val timers = mutableListOf<Timer>()
        val loading =
            CodeScopeLoading(scope, reader, review, display, isInContent = { true }) { action ->
                // Never expires by itself during a test; see expire().
                Timer(3_600_000) { action() }.apply { isRepeats = false }.also { timers += it }
            }
        val refreshTimer get() = timers[0]
        val activeTimer get() = timers[1]

        suspend fun until(condition: () -> Boolean) {
            while (!condition()) delay(1)
        }

        fun expire(timer: Timer) {
            assertTrue("The debounce should be waiting", timer.isRunning)
            timer.stop()
            timer.actionListeners.single().actionPerformed(ActionEvent(timer, ActionEvent.ACTION_PERFORMED, ""))
        }

        suspend fun nextLoad(index: Int): Load {
            until { reader.loads.size > index }
            return reader.loads[index]
        }

        suspend fun load(snapshot: CodeSnapshot) {
            val index = reader.loads.size
            loading.setScope(snapshot.scope, load = true)
            nextLoad(index).result.complete(snapshot)
            until { !loading.isReading && !display.loading }
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            val fixture = Fixture(scope)
            try {
                fixture.block()
            } finally {
                fixture.loading.dispose()
                scope.cancel()
            }
        }

    private fun snapshot(
        folder: String,
        text: String = "1",
    ) = codeSnapshot(codeFile("$folder/x.kt", text), scope = folder)

    @Test
    fun `a listed scope is read only once a view needs its files`() =
        test {
            val next = snapshot("next")
            loading.setScope(next.scope)
            loading.startReview(emptySet())
            until { !loading.isReading }
            assertEquals(next.scope, display.listed?.scope)
            assertEquals("Scope: next · 1 file listed", review.sourceLoader?.label?.invoke())
            assertTrue(reader.loads.isEmpty())

            val loader = checkNotNull(review.sourceLoader)
            loader.start()
            assertTrue(loader.isLoading())
            loader.start()
            nextLoad(0).result.complete(next)
            until { !loading.isReading }
            assertEquals("A second start must not read again", 1, reader.loads.size)
            assertSame(next, review.reviewed)
            assertNull(loading.listing)
            assertTrue(loading.isScopeLoaded)
            assertEquals("open view", review.waiting.last())
        }

    @Test
    fun `a preview leaves a waiting review on its own scope`() =
        test {
            val next = snapshot("next")
            loading.setScope(next.scope)
            loading.startReview(emptySet())
            until { !loading.isReading }
            loading.preview(snapshot("other").scope)
            until { !loading.isReading }
            assertEquals("other", display.listed?.scope?.path)
            assertTrue(reader.loads.isEmpty())

            checkNotNull(review.sourceLoader).start()
            nextLoad(0).result.complete(next)
            until { !loading.isReading }
            assertSame(next, review.reviewed)
            assertEquals("next", loading.scope?.path)
        }

    @Test
    fun `analyses load the scope and run once it is reviewed`() =
        test {
            val next = snapshot("next")
            loading.setScope(next.scope)
            loading.startReview(setOf(ReviewPipeline.SUMMARIES))
            val load = nextLoad(0)
            loading.openWallAfterLoad(LightVirtualFile("x.kt"))
            assertTrue(review.scheduled.isEmpty())
            load.result.complete(next)
            until { !loading.isReading }
            assertEquals(listOf(ReviewPipeline.SUMMARIES), review.scheduled)
            assertEquals(listOf("wall x.kt", "open view"), review.waiting.takeLast(2))
            // The scope is loaded now, so that further analyses need no reading.
            loading.startReview(setOf(ReviewPipeline.TOPICS))
            assertEquals(listOf(ReviewPipeline.SUMMARIES, ReviewPipeline.TOPICS), review.scheduled)
            assertEquals(1, reader.loads.size)
        }

    @Test
    fun `a replaced load is not applied and leaves nothing to run`() =
        test {
            loading.setScope(snapshot("first").scope)
            loading.startReview(setOf(ReviewPipeline.SUMMARIES))
            val first = nextLoad(0)
            loading.openWallAfterLoad(LightVirtualFile("x.kt"))
            val second = snapshot("second")
            loading.setScope(second.scope, load = true)
            first.result.complete(snapshot("first"))
            nextLoad(1).result.complete(second)
            until { !loading.isReading && !display.loading }
            assertSame(second, review.reviewed)
            assertSame(second, display.loaded)
            assertTrue(review.scheduled.isEmpty())
            assertFalse("wall x.kt" in review.waiting)
        }

    @Test
    fun `a failed load restores the active review and the edit held back for it`() =
        test {
            val active = snapshot("active")
            load(active)
            loading.setScope(snapshot("next").scope)
            until { !loading.isReading }
            loading.scheduleRefresh(CodeScopeWatch(active.scope))
            assertTrue(activeTimer.isRunning)
            loading.startReview(setOf(ReviewPipeline.SUMMARIES))
            assertFalse("The edit waits while another scope loads", activeTimer.isRunning)
            assertTrue(review.refreshing)

            nextLoad(1).result.completeExceptionally(IllegalStateException("gone"))
            until { !display.loading }
            assertEquals("Could not load next: gone", display.status)
            assertFalse(review.refreshing)
            assertSame(active, review.reviewed)
            assertTrue(review.scheduled.isEmpty())
            assertEquals("drop view", review.waiting.last())
            assertEquals("next", loading.scope?.path)

            expire(activeTimer)
            val reload = nextLoad(2)
            assertEquals(active.scope, reload.scope)
            assertSame(active, reload.previous)
            assertFalse(reload.showProgress)
            val edited = snapshot("active", "2")
            reload.result.complete(edited)
            until { review.reviewed === edited }
            assertNotNull("The preview stays", loading.listing)
        }

    @Test
    fun `cancelling the progress says how to retry`() =
        test {
            reader.listing = { throw CancellationException("stopped") }
            val next = snapshot("next")
            loading.setScope(next.scope)
            until { !loading.isReading }
            assertEquals("Listing next cancelled. Click Refresh to retry.", display.status)
            assertEquals(next.scope.absolutePath, display.toolTip)
            assertFalse(display.loading)

            loading.setScope(next.scope, load = true)
            nextLoad(0).result.completeExceptionally(CancellationException("stopped"))
            until { !display.loading }
            assertEquals("Loading next cancelled. Click Refresh to retry.", display.status)
            assertNull(loading.snapshot)
        }

    @Test
    fun `an edit during a load reads the scope again in full`() =
        test {
            val scope = snapshot("next").scope
            loading.setScope(scope, load = true)
            nextLoad(0)
            loading.scheduleRefresh(CodeScopeWatch(scope))
            expire(refreshTimer)
            val edited = snapshot("next", "2")
            nextLoad(1).result.complete(edited)
            until { !display.loading }
            assertSame(edited, review.reviewed)
        }

    @Test
    fun `an adopted source replaces the load and what was scheduled`() =
        test {
            loading.setScope(snapshot("next").scope)
            loading.startReview(setOf(ReviewPipeline.SUMMARIES))
            nextLoad(0)
            val adopted = snapshot("walk")
            loading.adopt(adopted)
            assertFalse(loading.isReading)
            assertSame(adopted, review.reviewed)
            assertEquals(adopted.scope, loading.scope)
            assertTrue(review.scheduled.isEmpty())
            assertFalse(display.loading)

            val waited = review.waiting.size
            loading.adopt(adopted)
            assertEquals("The same source changes nothing", waited, review.waiting.size)
        }

    @Test
    fun `nothing is read once disposed`() =
        test {
            val scope = snapshot("next").scope
            loading.setScope(scope, load = true)
            loading.scheduleRefresh(CodeScopeWatch(scope))
            loading.dispose()
            assertFalse(refreshTimer.isRunning)
            loading.scheduleRefresh(CodeScopeWatch(scope))
            assertFalse(refreshTimer.isRunning)
            loading.setScope(snapshot("other").scope)
            assertEquals(scope, loading.scope)
        }
}
