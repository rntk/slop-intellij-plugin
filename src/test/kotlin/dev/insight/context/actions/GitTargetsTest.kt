package dev.insight.context.actions

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.context.LinkedFile
import dev.insight.model.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitTargetsTest {
    @Test
    fun multiFileScopeTargetsEveryFileAcrossDirectories() {
        val topic =
            CodeContext(
                ContextScopeKind.CHANGE,
                "Topic",
                null,
                null,
                null,
                SourceSide.CURRENT,
                "",
                files = listOf("src/a/A.kt", "test/b/B.kt"),
            )
        val linked = listOf(LinkedFile("src/a/A.kt", "/p/src/a/A.kt"), LinkedFile("test/b/B.kt", "/p/test/b/B.kt"))

        assertEquals(
            listOf(GitTarget("src/a/A.kt", "/p/src/a/A.kt"), GitTarget("test/b/B.kt", "/p/test/b/B.kt")),
            gitTargets(topic, linked, emptyList()),
        )
    }

    @Test
    fun singleFileAndDirectoryUseTheirOwnPath() {
        val file = CodeContext(ContextScopeKind.FILE, "File", "src/A.kt", "/p/src/A.kt", null, SourceSide.CURRENT, "")
        assertEquals(listOf(GitTarget("src/A.kt", "/p/src/A.kt")), gitTargets(file, emptyList(), emptyList()))

        val directory = CodeContext(ContextScopeKind.DIRECTORY, "Dir", "src", "/p/src", null, SourceSide.CURRENT, "", files = emptyList())
        assertEquals(listOf(GitTarget("src", "/p/src")), gitTargets(directory, emptyList(), emptyList()))
    }

    @Test
    fun partOfAFileIsNotStagedAsTheWholeFile() {
        for (kind in listOf(ContextScopeKind.HUNK, ContextScopeKind.SELECTION, ContextScopeKind.LINE, ContextScopeKind.SYMBOL)) {
            val context = CodeContext(kind, "Part", "src/A.kt", "/p/src/A.kt", 1..2, SourceSide.CURRENT, "")
            assertTrue(gitTargets(context, emptyList(), emptyList()).isEmpty())
        }
    }

    @Test
    fun renameStagesBothNamesEvenWhenPickedOnTheOldSide() {
        val renamed = ReviewFile("src/New.kt", "/p/src/New.kt", "src/Old.kt", "renamed", "", "f")
        val before = CodeContext(ContextScopeKind.FILE_DIFF, "Diff", "src/Old.kt", null, null, SourceSide.BEFORE, "", isPatch = true)

        assertEquals(listOf(GitTarget("src/New.kt", "/p/src/New.kt", "/p/src/Old.kt")), gitTargets(before, emptyList(), listOf(renamed)))
    }

    @Test
    fun comparisonOfTwoRevisionsIsNotStagedFromTheCheckout() {
        val historical = ReviewFile("src/A.kt", "/p/src/A.kt", null, "modified", "", "f", afterLabel = "main · abc", workingTree = false)
        val file = CodeContext(ContextScopeKind.FILE_DIFF, "Diff", "src/A.kt", "/p/src/A.kt", null, SourceSide.AFTER, "", isPatch = true)

        assertFalse(canTargetGit(file, historical))
        assertTrue(gitTargets(file, emptyList(), listOf(historical)).isEmpty())
        assertTrue(canTargetGit(file, historical.copy(workingTree = true)))
    }

    @Test
    fun availabilityNeedsAWholeFileScopeWithAPath() {
        val empty = CodeContext(ContextScopeKind.CHANGE, "Topic", null, null, null, SourceSide.CURRENT, "", files = emptyList())
        assertFalse(canTargetGit(empty, null))
        val hunk = CodeContext(ContextScopeKind.HUNK, "Hunk", "src/A.kt", "/p/src/A.kt", 1..2, SourceSide.CURRENT, "")
        assertFalse(canTargetGit(hunk, null))
    }
}
