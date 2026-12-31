package dev.insight.diff.walk

import dev.insight.diff.DiffReviewState
import dev.insight.diff.ReviewSnapshot
import dev.insight.review.ReviewedMarkStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkViewedTest {
    private val user = RenameFixture.user.path

    private fun state(store: ReviewedMarkStore? = null) =
        DiffReviewState(marks = store).apply { update(ReviewSnapshot(RenameFixture.files, emptyList())) }

    private fun DiffReviewState.viewed() = walkthroughOrPending.hunks.filter(::isHunkViewed).map { it.id }

    @Test fun `a file is viewed once each of its hunks is`() {
        val state = state()
        state.setHunksViewed(listOf(WalkedFixture.DECL), true)
        assertEquals(listOf(WalkedFixture.DECL), state.viewed())
        assertFalse(state.reviewed.isReviewed(user))
        state.setHunksViewed(listOf(WalkedFixture.TTL), true)
        assertTrue(state.reviewed.isReviewed(user))
    }

    @Test fun `unmarking a hunk of a viewed file keeps its other hunks viewed`() {
        val state = state()
        state.setReviewedPaths(listOf(user), true)
        assertEquals(listOf(WalkedFixture.DECL, WalkedFixture.TTL), state.viewed())
        state.setHunksViewed(listOf(WalkedFixture.DECL), false)
        assertFalse(state.reviewed.isReviewed(user))
        assertEquals(listOf(WalkedFixture.TTL), state.viewed())
    }

    @Test fun `unmarking a file in another view unmarks its hunks`() {
        val state = state()
        state.setHunksViewed(listOf(WalkedFixture.DECL, WalkedFixture.TTL, WalkedFixture.A), true)
        state.setReviewedPaths(listOf(user), false)
        assertEquals(listOf(WalkedFixture.A), state.viewed())
    }

    @Test fun `marks are saved, and only an edited hunk loses its own`() {
        val store = ReviewedMarkStore()
        state(store).setHunksViewed(listOf(WalkedFixture.DECL, WalkedFixture.TTL, WalkedFixture.A), true)
        val reopened = state(store)
        assertEquals(listOf(WalkedFixture.DECL, WalkedFixture.TTL, WalkedFixture.A), reopened.viewed())

        val edited =
            RenameFixture.user.copy(
                patch =
                    RenameFixture.user.patch
                        .replace("val ttl = 60", "val ttl = 90")
                        .replace("-1,3 +1,3", "-4,3 +4,3"),
                fingerprint = "edited",
            )
        reopened.update(ReviewSnapshot(listOf(edited) + RenameFixture.files.drop(1), emptyList()))
        assertFalse(reopened.reviewed.isReviewed(user))
        assertEquals("The moved hunk stays viewed", listOf(WalkedFixture.DECL, WalkedFixture.A), reopened.viewed())
    }

    @Test fun `equal hunks of a file are marked apart`() {
        val rows = " a\n+b\n"
        val keys = walkViewedKeys(walkHunks(reviewFile("x.kt", "@@ -1,1 +1,2 @@\n$rows@@ -9,1 +10,2 @@\n$rows")))
        assertNotEquals(keys["x.kt#1"], keys["x.kt#2"])
    }

    @Test fun `every hunk is read once, under the step it belongs to most`() {
        val walk = WalkedFixture.running
        val shared = walk.steps.first().copy(hunks = walk.steps.first().hunks + WalkedFixture.TTL)
        val sections = walk.copy(steps = listOf(shared) + walk.steps.drop(1)).readingOrder()
        assertEquals(listOf("S1", "S2", null), sections.map { it.step?.id })
        assertEquals(listOf(WalkedFixture.TTL), sections[1].hunks)
        assertEquals(WalkedFixture.hunks.map { it.id }.sorted(), sections.flatMap { it.hunks }.sorted())
    }
}
