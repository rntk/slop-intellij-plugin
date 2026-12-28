package dev.insight.review

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.insight.llm.CompletionFn
import dev.insight.llm.completeJson
import dev.insight.review.ReviewSummaryCodec.Citations
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Summarizes bounded evidence pages of a single large leaf and reduces those page summaries in bounded groups until one
 * file summary remains, resolving every intermediate claim citation back to original evidence rows.
 */
internal class ReviewSummaryPageReducer(
    private val attempts: Int,
    maxGroupSize: Int,
    private val concurrency: Int = 2,
) {
    constructor(options: ReviewSummaryOptions) : this(options.attempts, options.foldersPerRequest, options.concurrency)

    private val maxGroupSize: Int = maxGroupSize.coerceAtLeast(2)

    init {
        require(attempts >= 1) { "At least one attempt is required." }
    }

    /** Summarizes every page in [pages] with [system] and reduces multi-page claims with [branchSystem]; [input] wraps the evidence. */
    suspend fun summarize(
        system: String,
        branchSystem: String,
        location: String,
        evidenceKind: String?,
        pages: List<SummaryEvidencePage>,
        input: (String) -> String,
        complete: CompletionFn,
    ): Summary {
        require(pages.isNotEmpty()) { "At least one evidence page is required." }

        suspend fun ask(
            prompt: String,
            item: JsonObject,
            allowed: Citations,
        ): Summary {
            var problem = "No usable summary returned."
            repeat(attempts) {
                val user = input(ReviewSummaryCodec.encode(listOf(item)))
                val answer = completeJson(complete, prompt, user, ReviewSummaryCodec.schema(1), maxTokens = 4864)
                val decoded = ReviewSummaryCodec.decode(answer, listOf(allowed))
                decoded.summaries[1]?.let { return it }
                problem = decoded.problems[1] ?: "Missing summary for id 1."
                item.addProperty("previous_answer_rejected", problem)
            }
            error(problem)
        }
        var summaries =
            pages.summarizeConcurrently { index, page ->
                val item =
                    page.evidence.deepCopy().apply {
                        addProperty("id", 1)
                        addProperty("kind", "chunk")
                        addProperty("location", location)
                        addProperty("part", "${index + 1} of ${pages.size}")
                    }
                ask(system, item, Citations.Lines(page.rows, page.changedRows))
            }
        // Bound reduction requests too: a very large patch must not produce an unbounded final prompt.
        while (summaries.size > 1) {
            summaries =
                summaries.chunked(maxGroupSize).summarizeConcurrently { _, children ->
                    if (children.size == 1) {
                        children.single()
                    } else {
                        val item =
                            JsonObject().apply {
                                addProperty("id", 1)
                                addProperty("kind", "file")
                                addProperty("location", location)
                                evidenceKind?.let { addProperty("evidence_kind", it) }
                                add(
                                    "children",
                                    JsonArray().apply {
                                        children.forEachIndexed { index, summary ->
                                            add(
                                                JsonObject().apply {
                                                    addProperty("child", "C${index + 1}")
                                                    evidenceKind?.let { addProperty("evidence_kind", it) }
                                                    add("claims", summary.claimsJson(index, labeled = true))
                                                },
                                            )
                                        }
                                    },
                                )
                            }
                        val combined = ask(branchSystem, item, Citations.Children(children.map { it.claims }))
                        resolveReducedCitations(combined, children)
                    }
                }
        }
        return summaries.single()
    }

    private suspend fun <T> List<T>.summarizeConcurrently(block: suspend (Int, T) -> Summary): List<Summary> =
        coroutineScope {
            val permits = Semaphore(concurrency.coerceAtLeast(1))
            mapIndexed { index, item -> async { permits.withPermit { block(index, item) } } }.awaitAll()
        }
}

/** Replaces each claim citation in [combined] with the deduplicated leaf sources from [children]. */
internal fun resolveReducedCitations(
    combined: Summary,
    children: List<Summary>,
): Summary =
    Summary(
        combined.segments.map { segment ->
            segment.copy(
                sources =
                    segment.sources
                        .flatMap { source ->
                            val claim = source as SummarySource.Claim
                            children[claim.child].segments[claim.segment].sources
                        }.distinct(),
            )
        },
    )
