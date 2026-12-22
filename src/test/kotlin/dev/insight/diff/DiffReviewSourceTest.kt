package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Test

class DiffReviewSourceTest {
    @Test
    fun `labels name what is compared and, outside local changes, the repository`() {
        fun label(
            mode: ReviewDiffMode,
            repository: String?,
        ) = ReviewDiffRequest(mode, repository, "main", "topic").label

        assertEquals(ReviewDiffMode.LOCAL.title, label(ReviewDiffMode.LOCAL, "/work/app"))
        assertEquals("main → working tree · app", label(ReviewDiffMode.WORKING_TREE, "/work/app/"))
        assertEquals("main → topic", label(ReviewDiffMode.REVISIONS, null))
        assertEquals("main → topic", label(ReviewDiffMode.REVISIONS, "/"))
        assertEquals("merge-base(main, topic) → topic · app", label(ReviewDiffMode.MERGE_BASE, "/work/app"))
    }
}
