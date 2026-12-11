package dev.insight.enrichment

import dev.insight.graph.SymbolKind
import java.util.concurrent.ConcurrentHashMap

/**
 * PSI-free description of one graph node, extracted once inside a read action. Everything after extraction
 * works on these facts only, so enrichment can run off the read lock and be unit tested without PSI.
 */
data class SymbolFacts(
    /** [dev.insight.graph.CallGraph] node id. */
    val id: Int,
    /** Stable across rebuilds: relative path, kind, container and name (plus an ordinal for overloads). */
    val key: String,
    val kind: SymbolKind,
    val name: String,
    val container: String,
    /** Project-relative path with `/` separators; null for symbols without a file. */
    val path: String?,
    /** Lower-case language id, for example `kotlin`, `java`, `python`. */
    val language: String?,
    /** Declaration header (annotations stripped, body excluded), at most a few lines. */
    val signature: String,
    /** Declaration source, truncated to a fixed budget; for files and classes an outline instead of the full text. */
    val code: String,
    val doc: String? = null,
    /** Annotation or decorator names without arguments, for example `Test`, `Service`, `app.route`. */
    val annotations: List<String> = emptyList(),
    /** Imports of the containing file. */
    val imports: List<String> = emptyList(),
    /** Hash of [signature], [code] and [doc]; cached judgments are reused while it is unchanged. */
    val contentHash: String,
    /** Full declaration hash: semantic summary caches must also notice edits beyond the excerpt budget. */
    val sourceHash: String = contentHash,
    val codeTruncated: Boolean = false,
)

/** Closed vocabulary for what a function contributes to its callers' operation; small models choose far better than they write. */
enum class FunctionRole(
    val id: String,
) {
    CORE("core"),
    VALIDATION("validation"),
    ERROR_HANDLING("error-handling"),
    LOGGING("logging"),
    PLUMBING("plumbing"),
    UTILITY("utility"),
    ;

    companion object {
        fun of(id: String?): FunctionRole? = entries.firstOrNull { it.id == id }
    }
}

/**
 * A model interpretation of one function, written from its source excerpt and its callees' summaries (bottom-up).
 * [single] means callers can read the function as one step; the compact chart does not open it automatically.
 */
data class FunctionSummary(
    val label: String,
    val description: String?,
    val role: FunctionRole?,
    val single: Boolean,
)

/**
 * Thread-safe store of cached LLM outputs keyed by request state and content hashes.
 * Cached responses can be reused when their keys match.
 */
interface EnrichmentCache {
    /** Generative outputs stored as JSON text. */
    fun text(key: String): String?

    fun putText(
        key: String,
        value: String,
    )

    /** Persists pending writes; a no-op for in-memory caches. */
    suspend fun flush() {}
}

class InMemoryEnrichmentCache : EnrichmentCache {
    private val texts = ConcurrentHashMap<String, String>()

    override fun text(key: String) = texts[key]

    override fun putText(
        key: String,
        value: String,
    ) {
        texts[key] = value
    }
}
