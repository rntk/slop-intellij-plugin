package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.review.WordScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffWordsModelTest {
    private fun file(
        path: String,
        patch: String = "@@ -1 +1 @@\n-oldWord\n+newWord\n",
    ) = ReviewFile(path, "/$path", null, "modified", patch, path)

    @Test
    fun `lists scopes, selects and falls back when files leave the snapshot`() {
        val model = DiffWordsModel()
        val files =
            listOf(
                file("src/a/One.kt", "@@ -1 +1 @@\n-oldOne\n+newOne\n"),
                file("src/b/Two.kt", "@@ -1 +1 @@\n+newTwo\n"),
                file("README.md", "@@ -1 +1 @@\n+readme\n"),
            )
        model.updateFiles(files)
        assertEquals(listOf("", "README.md", "src", "src/a", "src/a/One.kt", "src/b", "src/b/Two.kt"), model.scopes.map { it.path })
        assertEquals(2, model.scopes.single { it.path == "src" }.files)
        assertEquals("", model.scope.path)

        val dirB = model.scopes.single { it.path == "src/b" }
        assertEquals("src/b/ · 1", dirB.toString())
        assertTrue(model.selectScope(dirB))
        assertEquals(dirB, model.scope)
        assertFalse(model.selectScope(dirB))

        // When src/b leaves the snapshot, scope falls back to all changed files with updated count.
        model.updateFiles(files.take(1))
        assertEquals("", model.scope.path)
        assertEquals(1, model.scope.files)
    }

    @Test
    fun `word changes and diff overview share cached counts and reuse all-files cache`() {
        val model = DiffWordsModel()
        val files =
            listOf(
                file("a.kt", "@@ -1 +1 @@\n-oldOne\n+newOne\n"),
                file("b.kt", "@@ -0,0 +1 @@\n+newTwo\n"),
            )
        model.updateFiles(files)
        assertNull(model.countedAllWords)

        val allReq = model.pendingWordCount()!!
        assertEquals("", allReq.scope.path)
        assertSame(files, allReq.scopedFiles())
        val allCounts = wordChanges(files)
        assertTrue(model.setWordCount(allReq.files, allReq.scope, allCounts))
        assertSame(allCounts, model.countedAllWords)

        val changesPage = model.page(DiffWordView.CHANGES)
        assertSame(allCounts, changesPage.words)
        assertFalse(changesPage.updating)

        assertNull(model.pendingWordCount())
        val overviewPage = model.page(DiffWordView.OVERVIEW)
        assertSame(allCounts, overviewPage.words)
        assertFalse(overviewPage.updating)

        val scopeB = model.scopes.single { it.path == "b.kt" }
        assertTrue(model.selectScope(scopeB))
        val scopedReq = model.pendingWordCount()!!
        assertEquals(scopeB, scopedReq.scope)
        assertEquals(files.drop(1), scopedReq.scopedFiles())

        // While counting, page keeps previous words with updating = true.
        val updatingPage = model.page(DiffWordView.OVERVIEW)
        assertSame(allCounts, updatingPage.words)
        assertTrue(updatingPage.updating)

        val bCounts = wordChanges(files.drop(1))
        assertTrue(model.setWordCount(scopedReq.files, scopedReq.scope, bCounts))
        assertSame(bCounts, model.page(DiffWordView.OVERVIEW).words)
        assertSame(bCounts, model.page(DiffWordView.CHANGES).words)

        // Returning to all-files reuses allWords without requesting a new count.
        assertTrue(model.selectScope(model.scopes.first()))
        assertNull(model.pendingWordCount())
        assertSame(allCounts, model.page(DiffWordView.CHANGES).words)
    }

    @Test
    fun `constructs caches scoped construct changes`() {
        val model = DiffWordsModel()
        val files = listOf(file("a.kt"), file("b.kt"))
        model.updateFiles(files)

        val scopeA = model.scopes.single { it.path == "a.kt" }
        assertTrue(model.selectScope(scopeA))

        assertEquals(SemanticResult.Counting, model.page(DiffWordView.CONSTRUCTS, null).constructs)
        assertEquals(SemanticResult.Failed("boom"), model.page(DiffWordView.CONSTRUCTS, SemanticResult.Failed("boom")).constructs)

        val changes =
            SemanticChanges(
                listOf(
                    FileMetrics("a.kt", "modified", mapOf(Metric.BRANCHES to 0), mapOf(Metric.BRANCHES to 2), emptyList()),
                    FileMetrics("b.kt", "modified", mapOf(Metric.LOOPS to 1), mapOf(Metric.LOOPS to 0), emptyList()),
                ),
            )
        val pageA = model.page(DiffWordView.CONSTRUCTS, SemanticResult.Ready(changes))
        assertEquals(listOf("if"), pageA.constructWords!!.words.map { it.word })
        assertSame(pageA.constructWords, model.page(DiffWordView.CONSTRUCTS, SemanticResult.Ready(changes)).constructWords)

        assertTrue(model.selectScope(model.scopes.first()))
        val pageAll = model.page(DiffWordView.CONSTRUCTS, SemanticResult.Ready(changes))
        assertEquals(
            setOf("if", "loop"),
            pageAll.constructWords!!
                .words
                .map { it.word }
                .toSet(),
        )
    }

    @Test
    fun `stale word count results are ignored and reset restores defaults`() {
        val model = DiffWordsModel()
        val oldFiles = listOf(file("a.kt"))
        val newFiles = listOf(file("a.kt"), file("b.kt"))
        model.updateFiles(oldFiles)
        val staleReq = model.pendingWordCount()!!
        model.updateFiles(newFiles)

        assertFalse(model.setWordCount(staleReq.files, staleReq.scope, wordChanges(oldFiles)))
        assertNull(model.countedAllWords)

        assertTrue(model.selectScope(WordScope("b.kt", false, 1)))
        model.reset()
        assertEquals("", model.scope.path)
    }

    @Test
    fun `a new snapshot drops cached counts and shows the last words while refreshing`() {
        val model = DiffWordsModel()
        val oldFiles = listOf(file("a.kt"), file("b.kt"))
        model.updateFiles(oldFiles)
        val allReq = model.pendingWordCount()!!
        val allCounts = wordChanges(oldFiles)
        assertTrue(model.setWordCount(allReq.files, allReq.scope, allCounts))
        assertTrue(model.selectScope(WordScope("b.kt", false, 1)))
        val scopedReq = model.pendingWordCount()!!
        val scopedCounts = wordChanges(oldFiles.drop(1))
        assertTrue(model.setWordCount(scopedReq.files, scopedReq.scope, scopedCounts))

        model.updateFiles(listOf(file("a.kt"), file("b.kt")))
        assertNull(model.countedAllWords)
        val refreshing = model.page(DiffWordView.CHANGES)
        assertSame(scopedCounts, refreshing.words)
        assertTrue(refreshing.updating)

        // Returning to the earlier list instance does not revive its counts: they were released.
        model.updateFiles(oldFiles)
        assertNull(model.countedAllWords)
        assertSame(oldFiles, model.pendingWordCount()!!.files)
    }
}
