package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.model.RadarSymbolKind
import dev.insight.model.RadarSymbols
import dev.insight.model.chunkSource
import dev.insight.model.reviewFingerprint
import dev.insight.review.OutlineDeclaration
import dev.insight.review.ReviewSummaries
import dev.insight.review.reviewJson
import dev.insight.review.summarize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** A code file with its parts, as the loader builds it. */
internal fun codeFile(
    path: String,
    text: String,
) = CodeFile(path, "/project/$path", text, chunks = chunkSource(text))

internal fun codeSnapshot(
    vararg files: CodeFile,
    scope: String = "",
) = CodeSnapshot(CodeScope(scope, "/project/$scope".trimEnd('/')), files.sortedBy { it.path })

/** [count] top-level functions of about 330 characters each; [edited] changes the body of one of them. */
internal fun largeSource(
    count: Int = 120,
    edited: Int? = null,
): String =
    (1..count).joinToString("") { i ->
        "/** Computes step $i. */\nfun step$i(x: Int): Int {\n" +
            (1..8).joinToString("") { "    val v$it = x * $it + $i${if (i == edited) " + 1" else ""} // keeps the body long\n" } +
            "    return x\n}\n\n"
    }

/** Writes every missing summary bottom up as "<kind> <location>", like a model that answers each wave. */
internal fun fillAll(
    summaries: ReviewSummaries,
    save: ((Map<Int, String>) -> ReviewSummaries)? = null,
): ReviewSummaries {
    var current = summaries
    while (true) {
        val ready = current.ready()
        if (ready.isEmpty()) return current
        ready.chunked(ReviewSummaries.MAX_PER_CALL).forEach { batch ->
            current =
                (
                    save ?: { entries ->
                        current.summarize(entries)
                    }
                )(batch.associateWith { "${current.tree[it].kind.id} ${current.tree[it].location}" })
        }
    }
}

/** Runs [block] on the EDT, pumping events until it finishes, and returns its result or throws its failure. */
internal fun <T> runOnEdtPumping(
    seconds: Int = 20,
    block: suspend () -> T,
): T {
    val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    var result: Result<T>? = null
    coroutines.launch { result = runCatching { block() } }
    try {
        PlatformTestUtil.waitWithEventsDispatching("Suspending work should finish", { result != null }, seconds)
        return result!!.getOrThrow()
    } finally {
        coroutines.cancel()
    }
}

/** Pumps EDT events until [condition] holds, failing after ten seconds. */
internal fun waitFor(condition: () -> Boolean) =
    PlatformTestUtil.waitWithEventsDispatching("The expected view state was not reached", condition, 10)

/** A file that reads its text through [read] on use; its metadata describes [text] as captured. */
internal fun deferredCodeFile(
    path: String,
    text: String,
    absolutePath: String = "/project/$path",
    fileTypeName: String? = "Kotlin",
    onInvalidated: (() -> Unit)? = null,
    read: () -> String? = { text },
) = CodeFile.deferred(
    path = path,
    absolutePath = absolutePath,
    fingerprint = reviewFingerprint("code", path, text),
    chunks = emptyList(),
    stamp = 1L,
    length = text.toByteArray().size.toLong(),
    fileTypeName = fileTypeName,
    lineCount = text.removeSuffix("\n").split("\n").size,
    textLength = text.length,
    utf8Size = text.toByteArray().size,
    store = null,
    onInvalidated = onInvalidated,
    read = read,
)

/** A function of [file] spanning [lines] of [source], as deep topic extraction yields it. */
internal fun deepTopicAtom(
    name: String,
    lines: IntRange,
    file: String = "A.kt",
    source: String = (1..100).joinToString("\n") { "line $it" },
) = DeepTopicSource(
    path = "$file#$name:${lines.first}",
    filePath = file,
    absolutePath = "/root/$file",
    qualifiedName = name,
    symbolKind = RadarSymbolKind.FUNCTION,
    lines = lines,
    fileText = source,
    text = "",
    symbolCounts = null,
    fingerprint = "$file$name",
)

internal fun outlineDeclaration(
    name: String,
    lines: IntRange,
    kind: RadarSymbolKind = RadarSymbolKind.FUNCTION,
    children: List<OutlineDeclaration> = emptyList(),
    symbols: RadarSymbols = RadarSymbols(mapOf(kind to 1)),
) = OutlineDeclaration(kind, name, lines, bytes = 100, symbols = symbols, children = children)

/** Decides 0.9 for a block whose code mentions "retry" and 0.1 for any other; [onAsk] receives each request's question count. */
internal fun retryDecisions(onAsk: (Int) -> Unit = {}): DecisionFn =
    { request ->
        onAsk(request.questions.size)
        val answers =
            request.questions.mapValues { (_, question) ->
                val code =
                    question.instructions.asJsonObject
                        .getAsJsonObject("block")["code"]
                        .asString
                DecisionAnswer.Noul(if ("retry" in code) 0.9 else 0.1)
            }
        DecisionResponse("jev", answers, DecisionUsage(1, 1))
    }

/** The nodes a summary [request] asks to be written. */
internal fun summaryNodes(request: CompletionRequest): List<JsonObject> =
    JsonParser
        .parseString(request.messages.last { it.role == LlmRole.USER }.content)
        .asJsonObject["nodes"]
        .asJsonArray
        .map { it.asJsonObject }

/** Answers every summary request with "<kind> <location>" for each node. */
internal class SummaryModel {
    val requests = mutableListOf<CompletionRequest>()

    fun nodes(request: CompletionRequest): List<JsonObject> = summaryNodes(request)

    fun complete(request: CompletionRequest): Completion {
        synchronized(requests) { requests += request }
        return Completion(
            reviewJson.toJson(
                mapOf(
                    "summaries" to
                        nodes(request).map {
                            mapOf(
                                "id" to it["id"].asInt,
                                "segments" to
                                    listOf(
                                        mapOf(
                                            "text" to "${it["kind"].asString} ${it["location"].asString}",
                                            "from" to listOf(it["start_line"]?.asString ?: "1"),
                                        ),
                                    ),
                            )
                        },
                ),
            ),
        )
    }
}
