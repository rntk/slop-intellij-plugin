package dev.insight.diff.git

import dev.insight.InsightBundle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class GitContextLogicTest {
    @Test
    fun `pathspec file ends each path with a NUL`() {
        assertArrayEquals(byteArrayOf(), commitPathspecBytes(emptyList()))
        assertArrayEquals("a b.kt\u0000é/c.kt\u0000".toByteArray(Charsets.UTF_8), commitPathspecBytes(listOf("a b.kt", "é/c.kt")))
    }

    @Test
    fun `notification body escapes markup and breaks lines`() {
        assertEquals("", notificationBody(emptyList()))
        assertEquals("a &lt;b&gt; &amp; c<br>d", notificationBody(listOf("a <b> & c", "d")))
    }

    @Test
    fun `parseBatchCheckSizes parses valid entries, omits missing and ambiguous, rejects mismatched count`() {
        val specs = listOf("HEAD:a.kt", "HEAD:with space.kt", "HEAD:missing file.kt", "HEAD:ambig.kt", "HEAD:empty.kt")
        val output =
            listOf(
                "blob 1234",
                "blob 56",
                "HEAD:missing file.kt missing",
                "HEAD:ambig.kt ambiguous",
                "blob 0",
            )
        assertEquals(
            mapOf("HEAD:a.kt" to 1234L, "HEAD:with space.kt" to 56L, "HEAD:empty.kt" to 0L),
            parseBatchCheckSizes(specs, output),
        )
        assertEquals(emptyMap<String, Long>(), parseBatchCheckSizes(specs, output.dropLast(1)))
    }

    @Test
    fun `targets group by the first of their paths that lies in a repository`() {
        val repositories = mapOf("a/x" to "a", "a/y" to "a", "b/z" to "b")
        val (groups, outside) =
            groupTargets(listOf(listOf("a/x"), listOf("b/z"), listOf("gone", "a/y"), listOf("elsewhere")), repositories::get)
        assertEquals(1, outside)
        assertEquals(listOf("a", "b"), groups.map { it.repository })
        assertEquals(listOf(2, 1), groups.map { it.files })
        assertEquals(listOf("a/x", "gone", "a/y"), groups.first().paths)
    }

    @Test
    fun `the report counts what succeeded and names each failing repository`() {
        val (groups, _) = groupTargets(listOf(listOf("a1"), listOf("a2"), listOf("b1"))) { it.take(1) }
        val done = { files: Int, repositories: Int -> "staged $files in $repositories" }
        val outsideNote = InsightBundle.message("context.action.git.outside", 2)

        fun report(
            succeeded: List<RepositoryTargets<String, String>>,
            failed: List<Pair<RepositoryTargets<String, String>, String>>,
            outside: Int,
        ) = gitRunReport(succeeded, failed, outside, done) { "repo $it" }

        assertEquals(GitRunReport.Done("staged 3 in 2"), report(groups, emptyList(), 0))
        assertEquals(GitRunReport.Done("staged 3 in 2 $outsideNote"), report(groups, emptyList(), 2))
        assertEquals(
            GitRunReport.Failed(
                listOf(
                    "repo a: staged 2 in 1",
                    "repo b: " + InsightBundle.message("context.action.git.failed", 1, "locked"),
                    outsideNote,
                ),
            ),
            report(groups.take(1), listOf(groups[1] to "locked"), 2),
        )
        assertEquals(
            GitRunReport.Failed(listOf(InsightBundle.message("context.action.git.no.repository"))),
            report(emptyList(), emptyList(), 3),
        )
    }
}
