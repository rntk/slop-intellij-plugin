package dev.insight.diff.walk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WalkLinksTest {
    private val files = RenameFixture.files
    private val walk = Walkthrough(walkHunks(files))

    @Test
    fun `a line inside a hunk leads to that hunk`() {
        assertEquals("src/User.kt#1", walkLinkHunk(walk, files, "src/User.kt", null, 2..2)?.id)
        assertEquals("src/User.kt#2", walkLinkHunk(walk, files, "./src/User.kt", null, 21..21)?.id)
    }

    @Test
    fun `a line no hunk shows leads nowhere on the canvas`() {
        assertNull(walkLinkHunk(walk, files, "src/User.kt", null, 12..12))
        assertNull(walkLinkHunk(walk, files, "src/Other.kt", null, 1..1))
    }

    @Test
    fun `a file link without lines prefers a hunk already shown`() {
        assertEquals("src/User.kt#1", walkLinkHunk(walk, files, "src/User.kt", null, null)?.id)
        assertEquals("src/User.kt#2", walkLinkHunk(walk, files, "src/User.kt", null, null, preferred = setOf("src/User.kt#2"))?.id)
    }

    @Test
    fun `absolute and previous paths name the changed file`() {
        assertEquals("src/A.kt#1", walkLinkHunk(walk, files, "elsewhere/A.kt", "/p/src/A.kt", 6..6)?.id)
        assertEquals("src/New.kt", walkLinkFile(files, "src/Old.kt", null)?.path)
        assertEquals("src/New.kt#1", walkLinkHunk(walk, files, "src/Old.kt", null, 3..3)?.id)
    }
}
