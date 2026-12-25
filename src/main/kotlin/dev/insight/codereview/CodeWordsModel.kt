package dev.insight.codereview

import dev.insight.model.CodeFile
import dev.insight.review.WordScope
import dev.insight.review.pathWordScopes

internal sealed interface CodeWordCountState {
    val words: CodeWords? get() = null

    data object Counting : CodeWordCountState

    data class Refreshing(
        override val words: CodeWords,
    ) : CodeWordCountState

    data class Ready(
        override val words: CodeWords,
    ) : CodeWordCountState

    data class Failed(
        val message: String,
    ) : CodeWordCountState
}

internal data class CodeWordsPage(
    val count: CodeWordCountState,
    val scope: WordScope,
    val scopes: List<WordScope>,
    val view: CodeWordView,
)

/** Each attempt is a distinct token, even when a selection is revisited. */
internal class CodeWordCountRequest(
    val files: List<CodeFile>,
    val scope: WordScope,
    val view: CodeWordView,
) {
    fun matches(
        files: List<CodeFile>,
        scope: WordScope,
        view: CodeWordView,
    ) = this.files === files && this.scope == scope && this.view == view
}

/**
 * EDT-owned state. The scope is shared; each view keeps its own pending request, displayed count, and all-files count.
 * Cached results hold the snapshot they counted, so a new snapshot drops them and any pending request; only the displayed
 * words survive, as a refreshing placeholder.
 */
internal class CodeWordsModel(
    private val allFilesLabel: String = "All files in scope",
) {
    private class Result(
        val request: CodeWordCountRequest,
        val words: CodeWords,
    )

    private val last = mutableMapOf<CodeWordView, Result>()
    private val shown = mutableMapOf<CodeWordView, CodeWords>()
    private val allFiles = mutableMapOf<CodeWordView, Result>()
    private val pendings = mutableMapOf<CodeWordView, CodeWordCountRequest>()
    private val counts = mutableMapOf<CodeWordView, CodeWordCountState>()

    /** The request counting [view] right now, if any. */
    fun pending(view: CodeWordView): CodeWordCountRequest? = pendings[view]

    /** What the page of [view] shows. */
    fun count(view: CodeWordView): CodeWordCountState = counts[view] ?: CodeWordCountState.Counting

    private var scopesOf: List<CodeFile>? = null
    var scopes: List<WordScope> = listOf(WordScope("", true, 0, allFilesLabel))
        private set
    var scope: WordScope = scopes.first()
        private set

    /** Lists the scopes again when the snapshot changed; a scope whose files are gone falls back to every file. */
    fun updateFiles(files: List<CodeFile>) {
        forget(files)
        if (scopesOf === files) return
        scopesOf = files
        scopes = pathWordScopes(files.map { it.path }, allFilesLabel)
        scope = resolve(scope)
    }

    /** Returns false when [next] resolves to the current scope. */
    fun selectScope(next: WordScope): Boolean {
        val resolved = resolve(next)
        if (resolved == scope) return false
        scope = resolved
        return true
    }

    private var cachedFor: List<CodeFile>? = null

    /** Drops results and requests of an earlier snapshot so its files are not retained; keeps only the displayed words. */
    private fun forget(files: List<CodeFile>) {
        if (cachedFor === files) return
        cachedFor = files
        last.clear()
        allFiles.clear()
        pendings.clear()
    }

    private fun resolve(candidate: WordScope) =
        scopes.firstOrNull { it.path == candidate.path && it.directory == candidate.directory } ?: scopes.first()

    private fun cached(
        files: List<CodeFile>,
        scope: WordScope,
        view: CodeWordView,
    ): Result? = (if (scope.path.isEmpty()) allFiles else last)[view]?.takeIf { it.request.matches(files, scope, view) }

    fun countedWords(
        files: List<CodeFile>,
        scope: WordScope,
    ) = cached(files, scope, CodeWordView.WORDS)?.words

    fun begin(
        files: List<CodeFile>,
        scope: WordScope,
        view: CodeWordView,
    ): CodeWordCountRequest? {
        forget(files)
        if (pendings[view]?.matches(files, scope, view) == true) return null
        val cached = cached(files, scope, view)
        if (cached != null) {
            pendings.remove(view)
            last[view] = cached
            shown[view] = cached.words
            counts[view] = CodeWordCountState.Ready(cached.words)
            return null
        }
        counts[view] = shown[view]?.let { CodeWordCountState.Refreshing(it) } ?: CodeWordCountState.Counting
        return CodeWordCountRequest(files, scope, view).also { pendings[view] = it }
    }

    fun complete(
        request: CodeWordCountRequest,
        words: CodeWords,
    ) {
        if (pendings[request.view] !== request) return
        val result = Result(request, words)
        last[request.view] = result
        shown[request.view] = words
        if (request.scope.path.isEmpty()) allFiles[request.view] = result
        counts[request.view] = CodeWordCountState.Ready(words)
        pendings.remove(request.view)
    }

    fun fail(
        request: CodeWordCountRequest,
        message: String,
    ) {
        if (pendings[request.view] !== request) return
        counts[request.view] = CodeWordCountState.Failed(message)
        pendings.remove(request.view)
    }

    fun abandon(request: CodeWordCountRequest) {
        if (pendings[request.view] === request) pendings.remove(request.view)
    }
}
