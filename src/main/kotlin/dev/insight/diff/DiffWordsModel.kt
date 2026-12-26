package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.WordScope

/** The views of the Words category in Diff Review. */
internal enum class DiffWordView(
    val label: String,
    val hint: String,
) {
    CHANGES("Word changes", "Compare how often words occur in added and removed lines"),
    OVERVIEW("Diff overview", "Compare line counts and see how vocabulary shifted"),
    CONSTRUCTS("Constructs", "Source constructs removed on the left and added on the right"),
}

internal fun CanvasTabKey.DiffWordPage.toWordView(): DiffWordView =
    when (this) {
        CanvasTabKey.WordChanges -> DiffWordView.CHANGES
        CanvasTabKey.DiffOverview -> DiffWordView.OVERVIEW
        CanvasTabKey.WordConstructs -> DiffWordView.CONSTRUCTS
    }

internal fun DiffWordView.toTabKey(): CanvasTabKey.DiffWordPage =
    when (this) {
        DiffWordView.CHANGES -> CanvasTabKey.WordChanges
        DiffWordView.OVERVIEW -> CanvasTabKey.DiffOverview
        DiffWordView.CONSTRUCTS -> CanvasTabKey.WordConstructs
    }

/** A pending word-count request for [scope] within [files]. */
internal data class WordCountRequest(
    val files: List<ReviewFile>,
    val scope: WordScope,
) {
    /** The files in [scope]; all of them for the root scope. */
    fun scopedFiles(): List<ReviewFile> = if (scope.path.isEmpty()) files else files.filter { scope.contains(it.path) }
}

/** Immutable state rendered by the Words card; all expensive counting happens before building this snapshot. */
internal data class DiffWordsPage(
    val view: DiffWordView = DiffWordView.CHANGES,
    val scope: WordScope = WordScope("", true, 0),
    val scopes: List<WordScope> = listOf(scope),
    val words: WordChanges? = null,
    val updating: Boolean = false,
    val constructs: SemanticResult? = null,
    val constructWords: WordChanges? = null,
)

/**
 * Owns the Words subviews' scope listing/fallback, and scoped word/construct caches outside Swing.
 * Word changes and Diff overview share the same scoped [WordChanges]; Constructs only consumes [SemanticResult].
 */
internal class DiffWordsModel {
    private var files: List<ReviewFile> = emptyList()
    private var _scopes: List<WordScope> = wordScopes(emptyList())
    private var scopesReady = true
    private var _scope: WordScope = _scopes.first()

    private var allWords: Pair<List<ReviewFile>, WordChanges>? = null
    private var scopedWords: ScopedWordCount? = null
    private var lastWords: WordChanges? = null
    private var scopedConstructs: ScopedConstructCount? = null

    val scope: WordScope
        get() {
            ensureScopes()
            return _scope
        }

    val scopes: List<WordScope>
        get() {
            ensureScopes()
            return _scopes
        }

    /** All-files word counts when already counted for the current snapshot, else null; never triggers counting. */
    val countedAllWords: WordChanges? get() = allWords?.takeIf { it.first === files }?.second

    fun updateFiles(nextFiles: List<ReviewFile>) {
        if (files === nextFiles) return
        files = nextFiles
        scopesReady = false
        // Counts of the previous snapshot hold its files; drop them and keep only the displayed words while refreshing.
        allWords = null
        scopedWords = null
    }

    fun selectScope(next: WordScope): Boolean {
        ensureScopes()
        val resolved = resolveScope(next, _scopes)
        if (resolved == _scope) return false
        _scope = resolved
        return true
    }

    fun reset() {
        _scope = if (scopesReady) _scopes.first() else WordScope("", true, 0)
        scopedConstructs = null
    }

    /** Returns the scope and files to count off the EDT, or null when the scope is already cached. */
    fun pendingWordCount(): WordCountRequest? {
        ensureScopes()
        if (currentWords() != null) return null
        return WordCountRequest(files, _scope)
    }

    /**
     * Records a completed background word count for [targetFiles] and [targetScope].
     * Returns true when the result matches the currently active snapshot and scope.
     */
    fun setWordCount(
        targetFiles: List<ReviewFile>,
        targetScope: WordScope,
        result: WordChanges,
    ): Boolean {
        if (targetFiles !== files) return false
        if (targetScope.path.isEmpty()) allWords = targetFiles to result
        ensureScopes()
        if (targetScope != _scope) return false
        scopedWords = ScopedWordCount(targetFiles, targetScope, result)
        lastWords = result
        return true
    }

    /** Builds the immutable page snapshot for [view] and [semantic] without triggering any patch word counting. */
    fun page(
        view: DiffWordView,
        semantic: SemanticResult? = null,
    ): DiffWordsPage {
        ensureScopes()
        if (view == DiffWordView.CONSTRUCTS) {
            val changes = (semantic as? SemanticResult.Ready)?.changes
            val words =
                changes?.let { src ->
                    scopedConstructs?.takeIf { it.source === src && it.scope == _scope }?.words
                        ?: constructChanges(
                            if (_scope.path.isEmpty()) src else SemanticChanges(src.files.filter { _scope.contains(it.path) }),
                        ).also { scopedConstructs = ScopedConstructCount(src, _scope, it) }
                }
            return DiffWordsPage(
                view = view,
                scope = _scope,
                scopes = _scopes,
                constructs = semantic ?: SemanticResult.Counting,
                constructWords = words,
            )
        }
        val exact = currentWords()
        return DiffWordsPage(
            view = view,
            scope = _scope,
            scopes = _scopes,
            words = exact ?: lastWords,
            updating = exact == null,
        )
    }

    private fun ensureScopes() {
        if (scopesReady) return
        _scopes = wordScopes(files)
        _scope = resolveScope(_scope, _scopes)
        scopesReady = true
    }

    private fun resolveScope(
        candidate: WordScope,
        available: List<WordScope>,
    ): WordScope = available.firstOrNull { it.path == candidate.path && it.directory == candidate.directory } ?: available.first()

    private fun currentWords(): WordChanges? =
        if (_scope.path.isEmpty()) {
            allWords?.takeIf { it.first === files }?.second
        } else {
            scopedWords?.takeIf { it.files === files && it.scope == _scope }?.words
        }

    private data class ScopedWordCount(
        val files: List<ReviewFile>,
        val scope: WordScope,
        val words: WordChanges,
    )

    private data class ScopedConstructCount(
        val source: SemanticChanges,
        val scope: WordScope,
        val words: WordChanges,
    )
}
