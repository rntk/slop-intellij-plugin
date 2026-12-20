package dev.insight.codereview

/** Each extraction attempt is a distinct token, even when the same scope is revisited. */
internal class HeatScopeRequest internal constructor(
    val files: List<CodeFile>,
    val targetLines: IntRange?,
    val targetName: String?,
)

/**
 * EDT-owned scope, loading state, and accepted extracted files shared by [CodeHeatmapView] and [CodeMatchView].
 */
internal class HeatScopeModel {
    private data class ScopeKey(
        val files: List<Triple<String, String, String>>,
        val targetLines: IntRange?,
        val targetName: String?,
    )

    private var lastKey: ScopeKey? = null
    private var pending: HeatScopeRequest? = null

    var scopeLabel: String? = null
        private set
    var scopeNotice: String? = null
        private set
    var files: List<HeatFile> = emptyList()
        private set
    var placeholder: String? = "Loading code…"
        private set

    val isLoading: Boolean
        get() = pending != null

    val hasBlocks: Boolean
        get() = !isLoading && files.any { it.blocks.isNotEmpty() }

    val canScore: Boolean
        get() = hasBlocks

    fun canExport(hasHits: Boolean): Boolean = !isLoading && hasBlocks && hasHits

    fun setLoading(message: String) {
        placeholder = message
    }

    fun setError(message: String) {
        pending = null
        lastKey = null
        files = emptyList()
        placeholder = message
    }

    /**
     * Begins loading [files] if the scope key changed, clearing stale blocks immediately and returning a token for
     * [complete] or [fail]; returns null when the scope is unchanged.
     */
    fun begin(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
        scopeNotice: String? = null,
    ): HeatScopeRequest? {
        this.scopeLabel = scopeLabel
        this.scopeNotice = scopeNotice
        val key = ScopeKey(files.map { Triple(it.path, it.absolutePath, it.fingerprint) }, targetLines, targetName)
        if (key == lastKey) return null
        lastKey = key
        this.files = emptyList()
        placeholder = "Extracting PSI symbols…"
        return HeatScopeRequest(files, targetLines, targetName).also { pending = it }
    }

    fun complete(
        request: HeatScopeRequest,
        extracted: List<HeatFile>,
    ): Boolean {
        if (pending !== request) return false
        pending = null
        files = extracted
        placeholder = if (extracted.isEmpty()) "No code to score." else null
        return true
    }

    fun fail(
        request: HeatScopeRequest,
        message: String,
    ): Boolean {
        if (pending !== request) return false
        pending = null
        lastKey = null
        files = emptyList()
        placeholder = message
        return true
    }

    fun abandon(): Boolean {
        if (pending == null) return false
        pending = null
        lastKey = null
        return true
    }
}
