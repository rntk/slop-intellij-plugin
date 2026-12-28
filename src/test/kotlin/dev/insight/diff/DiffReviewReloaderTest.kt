package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.testing.QueueDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DiffReviewReloaderTest {
    private class Load(
        val input: DiffLoad,
    ) {
        val result = CompletableDeferred<ReviewSnapshot>()
    }

    // Unconfined: a load runs up to its pending result inside the call that starts it, and ends inside the one that completes it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val loads = mutableListOf<Load>()

    /** What the review and the view were told, in order; statuses are kept apart. */
    private val events = mutableListOf<String>()
    private var status = ""
    private var shown = ReviewSnapshot(emptyList(), emptyList())
    private var delayed: (() -> Unit)? = null
    private val afterEvent = mutableListOf<() -> Unit>()
    private val afterLocalChanges = mutableListOf<() -> Unit>()

    private val reloader = reloaderIn(scope)

    private fun reloaderIn(loadScope: CoroutineScope) =
        DiffReviewReloader(
            loadScope,
            object : ReloadedReview {
                override val snapshot get() = shown

                override fun markStale(paths: Set<String>) {
                    events += "stale $paths"
                }

                override fun invalidate(paths: Set<String>?) {
                    events += "invalidate $paths"
                }

                override suspend fun preloadCache(request: ReviewDiffRequest) {
                    events += "preload"
                }

                override fun update(snapshot: ReviewSnapshot): Int {
                    events += "update"
                    shown = snapshot
                    return 0
                }
            },
            object : DiffReloadView {
                override fun showStatus(text: String) {
                    status = text
                }

                override fun loadFailed() {
                    events += "failed"
                }

                override fun loadingStarted() {
                    events += "started"
                }

                override fun loadingEnded() {
                    events += "ended"
                }

                override fun showFiles() {
                    events += "files"
                }
            },
            object : DiffReloadTiming {
                override fun onUiThread(action: () -> Unit) = action()

                override fun afterEvent(action: () -> Unit) {
                    afterEvent += action
                }

                override fun restartDelay(action: () -> Unit) {
                    delayed = action
                }

                override fun stopDelay() {
                    delayed = null
                }
            },
            { afterLocalChanges += it },
        ) { input -> Load(input).also(loads::add).result.await() }

    @After
    fun tearDown() = scope.cancel()

    private fun snapshot(vararg paths: String) =
        ReviewSnapshot(paths.map { ReviewFile(it, "/p/$it", null, "modified", "", "fp-$it") }, emptyList())

    /** Loads [snapshot] first, forgetting what that told the review and the view. */
    private fun loaded(snapshot: ReviewSnapshot) {
        reloader.refresh()
        loads.single().result.complete(snapshot)
        loads.clear()
        events.clear()
    }

    private fun edit(vararg paths: String) = reloader.edited(paths.asSequence())

    private fun runAfterEvent() = afterEvent.toList().also { afterEvent.clear() }.forEach { it() }

    @Test
    fun `a load updates the review before its files and status show`() {
        reloader.refresh()
        assertEquals("Loading uncommitted changes…", status)
        loads.single().result.complete(snapshot("a.kt"))
        assertEquals(listOf("started", "preload", "update", "files", "ended"), events)
        assertEquals("1 files · 0 untracked outside review", status)
    }

    @Test
    fun `a newer load replaces the older one, which shows nothing`() {
        reloader.refresh()
        reloader.refresh()
        assertEquals(listOf("started", "started"), events)
        loads[0].result.complete(snapshot("old.kt"))
        assertEquals(listOf("started", "started"), events)
        loads[1].result.complete(snapshot("new.kt"))
        assertEquals(listOf("new.kt"), shown.files.map { it.path })
        assertEquals(1, events.count { it == "ended" })
    }

    @Test
    fun `a failed or cancelled load keeps the snapshot and says so`() {
        val before = snapshot("a.kt")
        loaded(before)
        reloader.refresh()
        loads[0].result.completeExceptionally(IOException("disk"))
        assertEquals("Could not load diff: disk", status)
        // As when the user stops the background progress.
        reloader.refresh()
        loads[1].result.completeExceptionally(CancellationException("stopped"))
        assertEquals("Diff loading cancelled. Refresh to retry.", status)
        assertEquals(listOf("started", "failed", "ended", "started", "ended"), events)
        assertSame(before, shown)
    }

    @Test
    fun `edits mark the review stale at once and stop it once after the event`() {
        loaded(snapshot("a.kt", "b.kt"))
        edit("/p/other.kt")
        assertTrue(events.isEmpty())
        assertNull(delayed)

        edit("/p/a.kt")
        edit("/p/b.kt", "/p/other.kt")
        assertEquals(listOf("stale [/p/a.kt]", "stale [/p/b.kt]"), events)
        assertEquals(1, afterEvent.size)
        runAfterEvent()
        assertEquals("invalidate ${setOf("/p/a.kt", "/p/b.kt")}", events.last())
        assertTrue(loads.isEmpty())
        delayed!!()
        assertEquals(1, loads.size)
    }

    @Test
    fun `an edit stops the load under way without a cancelled status`() {
        loaded(snapshot("a.kt"))
        reloader.refresh()
        edit("/p/a.kt")
        assertEquals(listOf("started", "stale [/p/a.kt]", "ended"), events)
        assertEquals("Loading uncommitted changes…", status)
    }

    @Test
    fun `a reload before the event ends stops the stale review first`() {
        loaded(snapshot("a.kt"))
        edit("/p/a.kt")
        reloader.refresh()
        assertEquals(listOf("stale [/p/a.kt]", "invalidate [/p/a.kt]", "started"), events)
        runAfterEvent()
        assertEquals(3, events.size)
    }

    @Test
    fun `a local changes update reloads without blocking the review`() {
        loaded(snapshot("a.kt"))
        reloader.localChangesUpdated()
        delayed!!()
        assertEquals(listOf("started"), events)
        assertEquals(shown.files, loads.single().input.previousFiles)
    }

    @Test
    fun `a comparison of commits ignores the working tree`() {
        reloader.apply(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic"))
        assertEquals(listOf("invalidate null", "started"), events)
        loads.single().result.complete(snapshot("a.kt"))
        events.clear()

        reloader.edited(sequence { error("Paths must not be read") })
        reloader.localChangesUpdated()
        assertTrue(events.isEmpty())
        assertNull(delayed)
        reloader.reloadAll()
        assertTrue("Commits need no update of the local changes", afterLocalChanges.isEmpty())
        assertEquals(2, loads.size)
    }

    @Test
    fun `an incomplete comparison changes nothing`() {
        loaded(snapshot("a.kt"))
        assertThrows(IllegalArgumentException::class.java) { reloader.apply(ReviewDiffRequest(ReviewDiffMode.REVISIONS)) }
        assertEquals(ReviewDiffMode.LOCAL, reloader.request.mode)
        assertTrue(events.isEmpty())
        assertTrue(loads.isEmpty())
    }

    @Test
    fun `included files load, and are forgotten once no longer untracked`() {
        val file = UntrackedFile("new.kt", "/p/new.kt")
        reloader.include(file, true)
        assertEquals("invalidate ${setOf("new.kt", "/p/new.kt")}", events.first())
        assertEquals(setOf("/p/new.kt"), loads[0].input.included)
        loads[0].result.complete(ReviewSnapshot(emptyList(), listOf(file)))
        assertEquals(setOf("/p/new.kt"), reloader.included)

        reloader.refresh()
        loads[1].result.complete(snapshot())
        assertTrue(reloader.included.isEmpty())
    }

    @Test
    fun `an explicit reload waits for the local changes and reads everything again`() {
        reloader.refresh()
        val memo = loads[0].input.memo
        reloader.refresh()
        assertSame(memo, loads[1].input.memo)
        reloader.reloadAll()
        assertEquals(2, loads.size)
        afterLocalChanges.single()()
        assertNotSame(memo, loads[2].input.memo)
    }

    @Test
    fun `a comparison is current until it fails, is replaced or is pinned over`() {
        val branches = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic")
        loaded(snapshot("a.kt"))
        assertTrue(reloader.isCurrent(ReviewDiffRequest()))
        assertFalse(reloader.isCurrent(branches))

        reloader.apply(branches)
        assertTrue("A load under way need not start again", reloader.isCurrent(branches))
        loads.single().result.completeExceptionally(IOException("No such revision"))
        assertEquals(listOf("invalidate null", "started", "failed", "ended"), events)
        assertFalse("Asking again retries a failed load", reloader.isCurrent(branches))

        reloader.apply(branches)
        loads.last().result.complete(snapshot("b.kt"))
        assertTrue(reloader.isCurrent(branches))
        reloader.pin()
        assertFalse(reloader.isCurrent(branches))
    }

    @Test
    fun `a pinned review ignores edits and reloads until the user asks again`() {
        loaded(snapshot("a.kt"))
        edit("/p/a.kt")
        events.clear()
        reloader.pin()
        runAfterEvent()
        assertNull(delayed)
        edit("/p/a.kt")
        reloader.localChangesUpdated()
        reloader.refresh()
        assertTrue(events.isEmpty())
        assertTrue(loads.isEmpty())

        reloader.apply(ReviewDiffRequest())
        assertEquals(1, loads.size)
    }

    @Test
    fun `a load stopped before it began still ends the loading state`() {
        val queue = QueueDispatcher()
        val reloader = reloaderIn(CoroutineScope(SupervisorJob() + queue))
        reloader.refresh()
        reloader.pin()
        assertEquals(listOf("started"), events)
        queue.runAll()
        assertEquals(listOf("started", "ended"), events)
        assertTrue(loads.isEmpty())
    }

    @Test
    fun `nothing reloads after disposal`() {
        loaded(snapshot("a.kt"))
        edit("/p/a.kt")
        events.clear()
        reloader.dispose()
        runAfterEvent()
        edit("/p/a.kt")
        reloader.refresh()
        assertNull(delayed)
        assertTrue(events.isEmpty())
        assertFalse(loads.any())
    }
}
