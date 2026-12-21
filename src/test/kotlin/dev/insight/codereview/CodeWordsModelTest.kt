package dev.insight.codereview

import dev.insight.review.WordScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodeWordsModelTest {
    private val files = listOf(codeFile("src/A.kt", "alpha"), codeFile("other/B.kt", "beta"))
    private val all = WordScope("", true, 2)
    private val src = WordScope("src", true, 1)
    private val words = CodeWords(listOf(CodeWord("alpha", 1, mapOf("src/A.kt" to 1))), 1, 1)
    private val constructs = CodeWords(listOf(CodeWord("loops", 1, mapOf("src/A.kt" to 1))), 1, 1)

    @Test
    fun `reuses all files counts independently for each view`() {
        val model = CodeWordsModel()
        val allWords = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        assertTrue(model.count(CodeWordView.WORDS) is CodeWordCountState.Counting)
        assertNull(model.begin(files, all, CodeWordView.WORDS))
        model.complete(allWords, words)

        val allConstructs = requireNotNull(model.begin(files, all, CodeWordView.CONSTRUCTS))
        model.complete(allConstructs, constructs)
        assertNull(model.begin(files, all, CodeWordView.WORDS))
        assertEquals(words, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)

        val scopedWords = requireNotNull(model.begin(files, src, CodeWordView.WORDS))
        assertEquals(CodeWordCountState.Refreshing(words), model.count(CodeWordView.WORDS))
        model.complete(scopedWords, constructs)
        assertNull(model.begin(files, all, CodeWordView.WORDS))
        assertEquals(words, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)
        assertNull(model.begin(files, all, CodeWordView.CONSTRUCTS))
        assertEquals(constructs, (model.count(CodeWordView.CONSTRUCTS) as CodeWordCountState.Ready).words)
    }

    @Test
    fun `ignores completions and failures from requests superseded by scope or snapshot`() {
        val model = CodeWordsModel()
        val oldScope = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        val currentScope = requireNotNull(model.begin(files, src, CodeWordView.WORDS))
        model.complete(oldScope, words)
        model.fail(oldScope, "stale failure")
        assertTrue(model.count(CodeWordView.WORDS) is CodeWordCountState.Counting)
        model.complete(currentScope, constructs)
        assertEquals(constructs, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)

        val equalSnapshot = files.toList()
        assertEquals(files, equalSnapshot)
        assertNotSame(files, equalSnapshot)
        val currentSnapshot = requireNotNull(model.begin(equalSnapshot, src, CodeWordView.WORDS))
        model.complete(currentScope, words)
        model.fail(currentScope, "stale snapshot")
        assertEquals(CodeWordCountState.Refreshing(constructs), model.count(CodeWordView.WORDS))
        model.complete(currentSnapshot, constructs)
        assertEquals(constructs, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)
    }

    @Test
    fun `counts each view on its own while sharing the scope`() {
        val model = CodeWordsModel()
        val wordsRequest = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        val constructsRequest = requireNotNull(model.begin(files, all, CodeWordView.CONSTRUCTS))
        assertTrue(model.pending(CodeWordView.WORDS) === wordsRequest)
        assertTrue(model.pending(CodeWordView.CONSTRUCTS) === constructsRequest)

        model.complete(constructsRequest, constructs)
        assertTrue(model.count(CodeWordView.WORDS) is CodeWordCountState.Counting)
        assertEquals(constructs, (model.count(CodeWordView.CONSTRUCTS) as CodeWordCountState.Ready).words)
        assertTrue(model.pending(CodeWordView.WORDS) === wordsRequest)
        model.complete(wordsRequest, words)
        assertEquals(words, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)
    }

    @Test
    fun `lists directory and file scopes and falls back to all files when the selected file disappears`() {
        val model = CodeWordsModel()
        val all3 = listOf(codeFile("src/a.kt", "alpha"), codeFile("src/sub/b.kt", "beta"), codeFile("src/sub/c.kt", "gamma"))
        model.updateFiles(all3)
        assertEquals(listOf("", "src", "src/a.kt", "src/sub", "src/sub/b.kt", "src/sub/c.kt"), model.scopes.map { it.path })
        assertEquals("All files in scope · 3", model.scope.toString())

        val directory = model.scopes.single { it.path == "src/sub" }
        assertTrue(model.selectScope(directory))
        assertEquals(2, model.scope.files)
        assertFalse(model.selectScope(directory))
        val directoryRequest = requireNotNull(model.begin(all3, model.scope, CodeWordView.WORDS))
        assertEquals(listOf("src/sub/b.kt", "src/sub/c.kt"), all3.filter { directoryRequest.scope.contains(it.path) }.map { it.path })

        assertTrue(model.selectScope(model.scopes.single { it.path == "src/sub/c.kt" }))
        assertEquals(listOf("src/sub/c.kt"), all3.filter { model.scope.contains(it.path) }.map { it.path })

        model.updateFiles(listOf(all3[0]))
        assertEquals("", model.scope.path)
        assertEquals(1, model.scope.files)
    }

    @Test
    fun `a completion delivered after a newer request is ignored and its selection is counted again`() {
        val model = CodeWordsModel()
        val first = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        val second = requireNotNull(model.begin(files, src, CodeWordView.WORDS))
        model.complete(second, constructs)
        model.complete(first, words)
        assertEquals(constructs, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)
        assertNull("the stale result was not cached for all files", model.countedWords(files, all))
        assertNotNull(model.begin(files, all, CodeWordView.WORDS))
    }

    @Test
    fun `failure and abandonment allow retry and ignore old requests`() {
        val model = CodeWordsModel()
        val failed = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        model.fail(failed, "count failed")
        assertEquals("count failed", (model.count(CodeWordView.WORDS) as CodeWordCountState.Failed).message)

        val abandoned = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        model.abandon(abandoned)
        val retry = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        model.complete(abandoned, constructs)
        model.fail(failed, "old failure")
        model.complete(retry, words)
        assertEquals(words, (model.count(CodeWordView.WORDS) as CodeWordCountState.Ready).words)
    }

    @Test
    fun `a new snapshot drops cached results and pending requests but keeps the displayed words`() {
        val model = CodeWordsModel()
        val allWords = requireNotNull(model.begin(files, all, CodeWordView.WORDS))
        model.complete(allWords, words)
        val scoped = requireNotNull(model.begin(files, src, CodeWordView.WORDS))

        val next = files.toList()
        model.updateFiles(next)
        assertNull(model.pending(CodeWordView.WORDS))
        assertNull(model.countedWords(files, all))
        model.complete(scoped, constructs)
        assertNull(model.countedWords(files, src))

        assertNotNull(model.begin(next, all, CodeWordView.WORDS))
        assertEquals(CodeWordCountState.Refreshing(words), model.count(CodeWordView.WORDS))
        assertNotNull("the earlier snapshot is counted again", model.begin(files, all, CodeWordView.WORDS))
    }
}
