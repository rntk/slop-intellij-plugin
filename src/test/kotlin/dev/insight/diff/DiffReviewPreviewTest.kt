package dev.insight.diff

import dev.insight.model.ReviewFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DiffReviewPreviewTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val loads = mutableListOf<Pair<DiffLoad, CompletableDeferred<ReviewSnapshot>>>()
    private var status = ""
    private var loading = false
    private var shown = 0
    private val preview =
        DiffReviewPreview(
            scope,
            object : DiffReloadView {
                override fun showStatus(text: String) {
                    status = text
                }

                override fun loadingStarted() {
                    loading = true
                }

                override fun loadingEnded() {
                    loading = false
                }

                override fun showFiles() {
                    shown++
                }
            },
        ) { input -> CompletableDeferred<ReviewSnapshot>().also { loads += input to it }.await() }
    private val revisions = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/p", "main", "topic")
    private val snapshot = ReviewSnapshot(listOf(ReviewFile("a.kt", "/p/a.kt", null, "modified", "", "fp")), emptyList())

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `only the latest comparison picked shows`() {
        preview.show(ReviewDiffRequest(), emptySet())
        preview.show(revisions, emptySet())
        preview.show(revisions, emptySet())
        assertEquals("The same comparison is not loaded twice", 2, loads.size)
        loads.first().second.complete(ReviewSnapshot(emptyList(), emptyList()))
        assertTrue(loading)
        assertEquals(0, shown)
        loads.last().second.complete(snapshot)
        assertFalse(loading)
        assertEquals(snapshot, preview.snapshot)
        assertTrue(status, status.startsWith("1 files"))
    }

    @Test
    fun `a failure shows its reason and no files of the comparison before it`() {
        preview.show(ReviewDiffRequest(), emptySet())
        loads.last().second.complete(snapshot)
        preview.show(revisions, emptySet())
        loads.last().second.completeExceptionally(IOException("Unknown revision"))
        assertNull(preview.snapshot)
        assertEquals(2, shown)
        assertFalse(loading)
        assertTrue(status, "Unknown revision" in status)
    }

    @Test
    fun `untracked files start as in the review and are forgotten when the preview closes`() {
        val untracked = UntrackedFile("b.kt", "/p/b.kt")
        preview.show(ReviewDiffRequest(), setOf("/p/c.kt"))
        preview.include(untracked, true)
        assertEquals(setOf("/p/c.kt", "/p/b.kt"), loads.last().first.included)
        assertTrue(preview.close())
        assertFalse(preview.isActive)
        assertTrue(preview.included.isEmpty())
        loads.last().second.complete(snapshot)
        assertEquals("A closed preview shows nothing", 0, shown)
        assertFalse(preview.close())
    }
}
