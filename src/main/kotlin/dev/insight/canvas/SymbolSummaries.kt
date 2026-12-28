package dev.insight.canvas

import com.google.gson.JsonPrimitive
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import dev.insight.callgraph.DeclarationSpan
import dev.insight.core.Hashing
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewDiskCache
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun DeclarationSpan.summarySource(
    path: String,
    text: String,
): SymbolSummarySource? {
    if (offsets.isEmpty() || offsets.first < 0 || offsets.last >= text.length) return null
    return SymbolSummarySource(path, firstLine, column, name, text.substring(offsets).trimEnd('\n'))
}

internal data class SymbolSummarySource(
    val path: String,
    val firstLine: Int,
    val column: Int,
    val name: String?,
    val text: String,
) {
    internal val input = CanvasSummaryInput(CardKind.SYMBOL, name, path, firstLine, text, symbolKind = "declaration")

    /**
     * Identifies the declaration, independently of the user's prompts: it hashes the bundled request.
     * [SymbolSummaryCache] adds their customizations to it for each answer.
     */
    internal val key by lazy {
        val bundled = canvasSummaryMessages(input, Prompts.BUNDLED, sourceOnly = true)
        Hashing.sha256(column.toString(), text, *bundled.map { it.content }.toTypedArray())
    }
}

/**
 * Project-local answers for declaration summaries shared by Canvas sessions and the Charts preview. Keys are
 * [SymbolSummarySource.key]; answers are kept apart per customization of the prompts.
 */
@Service(Service.Level.PROJECT)
internal class SymbolSummaryCache(
    project: Project,
) {
    private val disk = ReviewDiskCache.forProject(project)
    private val entries =
        object : LinkedHashMap<String, String?>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>) = size > 256
        }
    private val locks = Array(32) { Mutex() }

    fun checked(key: String): Boolean = cacheKey(key).let { synchronized(entries) { it in entries } }

    fun peek(key: String): String? = cacheKey(key).let { synchronized(entries) { entries[it] } }

    private fun cacheKey(
        key: String,
        prompts: Prompts = configuredPrompts(),
    ) = prompts.cacheKey(CanvasSummaryPrompts.SYMBOL_PIPELINE, key)

    private fun remember(
        key: String,
        text: String?,
    ) {
        synchronized(entries) { entries[key] = text }
    }

    private fun lock(key: String) = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]

    suspend fun read(key: String): String? = cacheKey(key).let { lock(it).withLock { load(it) } }

    suspend fun summarize(
        source: SymbolSummarySource,
        complete: () -> CompletionFn,
        refresh: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): String {
        val prompts = configuredPrompts()
        val key = cacheKey(source.key, prompts)
        return lock(key).withLock {
            if (!refresh) load(key)?.let { return@withLock it }
            val summarizer =
                CanvasSummarizer(
                    { request ->
                        val completion = withContext(Dispatchers.IO) { complete() }
                        completion(request)
                    },
                    prompts,
                )
            val text = summarizer.summarizeDeclaration(source.input, onProgress)
            remember(key, text)
            disk?.let { withContext(Dispatchers.IO) { it.write(CATEGORY, key, key, JsonPrimitive(text)) } }
            text
        }
    }

    private suspend fun load(key: String): String? {
        synchronized(entries) { if (key in entries) return entries[key] }
        val cached = disk?.let { withContext(Dispatchers.IO) { it.read(CATEGORY, key, key) } }
        val value = (cached as? JsonPrimitive)?.takeIf { it.isString }?.asString?.takeIf { it.isNotBlank() }
        remember(key, value)
        return value
    }

    private companion object {
        const val CATEGORY = "symbol-summaries"
    }
}
