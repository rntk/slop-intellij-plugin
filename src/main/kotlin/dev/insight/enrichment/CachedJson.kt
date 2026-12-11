package dev.insight.enrichment

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.core.runCatchingReported
import dev.insight.llm.CompletionFn
import dev.insight.llm.completeJson
import dev.insight.llm.generativeCacheKey
import dev.insight.llm.parseJsonObjectLeniently

private object CachedJson

private val LOG = logger<CachedJson>()

/** Answers from [cache] or [completeJson]. Calls [onRequest] once per model request made. */
internal suspend fun cachedJson(
    cache: EnrichmentCache,
    kind: String,
    complete: CompletionFn,
    system: String,
    user: String,
    schema: JsonObject,
    maxTokens: Int,
    onRequest: () -> Unit,
): JsonObject? {
    val key = generativeCacheKey(kind, system, user, schema.toString())
    cache
        .text(key)
        ?.let(::parseJsonObjectLeniently)
        ?.let { return it }
    val counted: CompletionFn = {
        onRequest()
        complete(it)
    }
    return runCatchingReported(LOG, "Generative request '$kind' failed") {
        completeJson(counted, system, user, schema, maxTokens).also {
            cache.putText(key, it.toString())
        }
    }.getOrNull()
}
