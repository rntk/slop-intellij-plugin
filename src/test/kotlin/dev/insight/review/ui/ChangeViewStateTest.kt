package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.SourceChunk
import dev.insight.review.SummaryKind
import dev.insight.review.buildSummaryTree
import dev.insight.review.topicOutline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Folding and level selection in the Summaries and Topics view states. */
class ChangeViewStateTest {
    private fun file(path: String) = CodeFile(path, "/repo/$path", "val answer = 42\n")

    private fun parts() = List(3) { SourceChunk(it, (it * 10 + 1)..(it * 10 + 10), "h$it") }

    @Test
    fun testLevelsAndFilesOpenOnlyFolderBranchesNotChunkedFiles() {
        val big = file("a/Big.kt")
        val files = listOf(big, file("a/Other.kt"), file("b/Small.kt"), file("b/Other2.kt"))
        val chunked = buildSummaryTree(files, chunks = { if (it == big) parts() else emptyList() })
        val plain = buildSummaryTree(files)
        val file = chunked.nodes.single { it.identity == "file:a/Big.kt" }
        assertTrue(file.children.isNotEmpty())
        assertFalse(isFolderBranch(file))
        assertTrue(chunked.nodes.filter { it.kind == SummaryKind.CHUNK }.none(::isFolderBranch))
        assertTrue(isFolderBranch(chunked.root))
        assertEquals(ChangeSummariesViewState.branchLevels(plain), ChangeSummariesViewState.branchLevels(chunked))

        val state = ChangeSummariesViewState()
        state.update(chunked)
        // A small tree opens its folders, but a file with parts stays folded.
        assertTrue(state.expanded.containsAll(chunked.nodes.filter(::isFolderBranch).map { it.identity }))
        assertFalse(file.identity in state.expanded)
        val levels = ChangeSummariesViewState.branchLevels(chunked)
        assertEquals(levels, state.shownLevel(chunked))
        state.selectLevel(1, chunked)
        assertEquals(setOf("root"), state.expanded)
        assertEquals(1, state.shownLevel(chunked))
        state.selectLevel(levels, chunked)
        assertFalse(file.identity in state.expanded)
        assertEquals(levels, state.shownLevel(chunked))
        // Opening a file by hand does not change the level the folders show.
        state.toggle(file.identity)
        assertEquals(levels, state.shownLevel(chunked))
    }

    @Test
    fun testLevelSelectionOverridesSearchExpansionAndAppliesToNewFolders() {
        val files =
            listOf(file("root.kt")) +
                (1..6).map { depth ->
                    file((1..depth).joinToString("/") { "dir$it" } + "/file$depth.kt")
                }
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val state =
            ChangeSummariesViewState().apply {
                update(tree)
                fuzzy = "file6"
            }
        val deep = tree.nodes.single { it.kind == SummaryKind.DIRECTORY && tree.depth(it.id) == 4 }
        assertTrue(state.isOpen(deep, summaries))
        state.selectLevel(4, tree)
        assertFalse("Search must not reopen a deeper folder", state.isOpen(deep, summaries))
        state.selectLevel(3, tree)
        for (node in tree.nodes.filter(::isFolderBranch)) {
            assertEquals(node.identity, tree.depth(node.id) < 3, state.isOpen(node, summaries))
        }
        assertEquals(3, state.fork().selectedLevel)

        val updated =
            buildSummaryTree(
                files +
                    listOf(
                        file("dir1/new/one.kt"),
                        file("dir1/new/two.kt"),
                        file("dir1/dir2/dir3/new/one.kt"),
                        file("dir1/dir2/dir3/new/two.kt"),
                    ),
            )
        state.update(updated)
        assertTrue("directory:dir1/new" in state.expanded)
        assertFalse("directory:dir1/dir2/dir3/new" in state.expanded)
    }

    @Test
    fun testLargeTopicOutlinesStartAtTheFirstLevelOnlyWhenAsked() {
        val files = List(250) { file("src/f$it.kt") }
        var topics = ReviewTopics(files)
        files.forEachIndexed { index, file -> topics = topics.assign(file.path, "Area${index % 5}>Part${index % 10}") }
        val outline = topicOutline(topics)
        val deep = outline.nodes.first { it.level == 1 }

        val folding = ChangeTopicsViewState(foldLargeOutline = true)
        folding.update(outline)
        assertEquals(1, folding.level)
        assertTrue(folding.isCollapsed(deep))
        assertFalse(folding.isCollapsed(outline.nodes.first { it.level == 0 }))

        val plain = ChangeTopicsViewState()
        plain.update(outline)
        assertNull(plain.level)
        assertFalse(plain.isCollapsed(deep))

        val small = topicOutline(ReviewTopics(files.take(20)).assign(files[0].path, "A>B"))
        val smallState = ChangeTopicsViewState(foldLargeOutline = true)
        smallState.update(small)
        assertNull(smallState.level)
    }
}
