package dev.insight.codereview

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

/** EDT-owned state. Each view keeps its last displayed count and its all-files count. */
internal class CodeWordsModel(
    private val allFilesLabel: String = "All files in scope",
) {
    private class Result(
        val request: CodeWordCountRequest,
        val words: CodeWords,
    )

    private val last = mutableMapOf<CodeWordView, Result>()
    private val allFiles = mutableMapOf<CodeWordView, Result>()
    var pending: CodeWordCountRequest? = null
        private set
    var count: CodeWordCountState = CodeWordCountState.Counting
        private set

    private var scopesOf: List<CodeFile>? = null
    var scopes: List<WordScope> = listOf(WordScope("", true, 0, allFilesLabel))
        private set
    var scope: WordScope = scopes.first()
        private set

    /** Lists the scopes again when the snapshot changed; a scope whose files are gone falls back to every file. */
    fun updateFiles(files: List<CodeFile>) {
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
        if (pending?.matches(files, scope, view) == true) return null
        val cached = cached(files, scope, view)
        if (cached != null) {
            pending = null
            last[view] = cached
            count = CodeWordCountState.Ready(cached.words)
            return null
        }
        count = last[view]?.let { CodeWordCountState.Refreshing(it.words) } ?: CodeWordCountState.Counting
        return CodeWordCountRequest(files, scope, view).also { pending = it }
    }

    fun complete(
        request: CodeWordCountRequest,
        words: CodeWords,
    ) {
        if (pending !== request) return
        val result = Result(request, words)
        last[request.view] = result
        if (request.scope.path.isEmpty()) allFiles[request.view] = result
        count = CodeWordCountState.Ready(words)
        pending = null
    }

    fun fail(
        request: CodeWordCountRequest,
        message: String,
    ) {
        if (pending !== request) return
        count = CodeWordCountState.Failed(message)
        pending = null
    }

    fun abandon(request: CodeWordCountRequest) {
        if (pending === request) pending = null
    }
}
