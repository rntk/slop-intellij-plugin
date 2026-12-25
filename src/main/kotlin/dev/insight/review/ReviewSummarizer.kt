package dev.insight.review

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolChatRunner
import dev.insight.llm.CompletionFn
import dev.insight.llm.LlmApiException
import dev.insight.llm.LlmContextLimitException
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmTruncatedException
import dev.insight.llm.clipLine
import dev.insight.llm.completeJson
import dev.insight.llm.forEachConcurrently
import dev.insight.llm.parseJsonObjectLeniently
import dev.insight.model.SummaryKind
import dev.insight.prompts.PromptTemplates
import dev.insight.review.ReviewSummaryCodec.Citations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private val LOG = logger<ReviewSummarizer>()
private const val JSON_ONLY = "Answer with only the JSON object, no other text."

data class ReviewSummaryOptions(
    /** Evidence characters per page; diff pages are all summarized before reducing the whole file. */
    val patchChars: Int = 6_000,
    /** Inlined evidence characters per request, so small files share one request. */
    val batchChars: Int = 24_000,
    val filesPerRequest: Int = 8,
    val foldersPerRequest: Int = 4,
    val concurrency: Int = 2,
    /** Requests per node before it is given up; the folders above it then keep their names. */
    val attempts: Int = 5,
    /** Tool rounds for a request whose evidence was cut. */
    val maxToolRounds: Int = 100,
    /** Characters of the file overview supplied by an evidence adapter. */
    val overviewChars: Int = 4_000,
)

data class ReviewSummaryRun(
    val summaries: ReviewSummaries,
    val requests: Int,
    val error: String?,
)

/** What a summary request shows of a leaf (a file, or a part of a large file) and the instructions around it. */
internal interface SummaryEvidence {
    /**
     * Inline characters of a leaf's evidence, for batching. Above [ReviewSummaryOptions.patchChars] the evidence is cut,
     * so the leaf gets a request of its own, with the read tool when there is one.
     */
    fun size(node: SummaryNode): Int

    /** The numbers of a leaf's evidence lines that its summary may cite, as [describe] numbers them; empty when it has none. */
    fun rows(node: SummaryNode): IntRange

    /** A summary established by the leaf's metadata alone, such as a source file with zero lines. */
    fun localSummary(node: SummaryNode): Summary? = null

    /** Changed patch rows, or null for source evidence where every row describes current code. */
    fun changedRows(node: SummaryNode): Set<Int>? = null

    /** Evidence provenance, retained when children are condensed. */
    fun evidenceKind(node: SummaryNode): String? = null

    /**
     * Adds a leaf's evidence to its request [item], which already holds id, kind and location; inlines at most [limit]
     * characters. Every evidence line starts with its number from [rows] and "|".
     */
    fun describe(
        node: SummaryNode,
        item: JsonObject,
        limit: Int,
    )

    /** Complete, bounded pages for a large leaf; null retains the adapter's normal request path. */
    fun pages(
        node: SummaryNode,
        limit: Int,
    ): List<SummaryEvidencePage>? = null

    /** Instructions shared by every leaf request of a run, with the per-run focus last so the prefix stays cached. */
    fun leafSystem(
        tree: ReviewSummaryTree,
        focus: String,
    ): String

    /** Instructions for nodes written from their children's summaries: folders, groups, files with parts, topics, the root. */
    fun branchSystem(focus: String): String

    /** Adds what code knows about a branch beyond its children's summaries, such as how they relate; nothing by default. */
    fun describeBranch(
        node: SummaryNode,
        item: JsonObject,
    ) {}
}

internal data class SummaryEvidencePage(
    val evidence: JsonObject,
    val rows: IntRange,
    val changedRows: Set<Int>? = null,
)

/** Shared writing policy for source and diff summaries at every level of the tree. */
internal val SUMMARY_WRITING_GUIDANCE = PromptTemplates.load("review-summary-writing.md")

/** How a summary is split into segments, shared by every request. */
internal val SUMMARY_SEGMENT_GUIDANCE = PromptTemplates.load("review-summary-segments.md")

/** Citations of a leaf's own evidence lines. */
internal val LEAF_CITATION_GUIDANCE = PromptTemplates.load("review-leaf-citations.md")

/** Citations of the children's claims, which link a summary to the summaries it condenses. */
internal val BRANCH_CITATION_GUIDANCE = PromptTemplates.load("review-branch-citations.md")

/** The focus line after cacheable summary instructions, before optional query context; empty without a focus. */
internal fun summaryFocusLine(focus: String): String = if (focus.isEmpty()) "" else "\n\nThe user asked to focus on: ${focus.clipLine(300)}"

/**
 * Writes the summary tree bottom up. Code walks the tree in waves of ready nodes (leaves, then branches whose children
 * are done, up to the root), batches each wave into JSON requests and saves every answer as it arrives, so the model
 * never pages, tracks progress or picks nodes. Leaves (files, or parts of large files) carry their [evidence] inline;
 * adapters may supply complete pages for a large leaf, reduced to a file summary with citations to original rows.
 * Other cut evidence may use [readTool]. Branches are written from their children's summaries alone.
 */
class ReviewSummarizer internal constructor(
    private val complete: CompletionFn,
    private val readTool: ChatTool?,
    private val options: ReviewSummaryOptions,
    internal val evidence: SummaryEvidence,
    private val maxContextChars: Int,
    private val pageReducer: ReviewSummaryPageReducer,
) {
    internal constructor(
        complete: CompletionFn,
        readTool: ChatTool?,
        options: ReviewSummaryOptions = ReviewSummaryOptions(),
        evidence: SummaryEvidence,
        maxContextChars: Int = 64_000,
    ) : this(complete, readTool, options, evidence, maxContextChars, ReviewSummaryPageReducer(options))

    /**
     * [save] stores a batch and returns the current summaries; it throws when the snapshot changed, which ends the run.
     * [onProgress] reports saved nodes initially and after each batch, serialized across concurrent requests.
     */
    suspend fun run(
        start: ReviewSummaries,
        focus: String,
        save: suspend (Map<Int, Summary>) -> ReviewSummaries,
        onToolCall: suspend (ToolCallEvent) -> Unit = {},
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        /** Limits generation to these nodes; existing text outside them is only context. */
        nodeIds: Set<Int>? = null,
        /** Adds query context without changing the normal summary instructions or the run's explicit focus. */
        queryContext: String = "",
        /** Optional instructions for this regeneration, preserved in full including paragraph breaks. */
        instructions: String = "",
        reuseSingleChildren: Boolean = true,
    ): ReviewSummaryRun {
        var current = start
        val tries = HashMap<Int, Int>()
        // Why a node's last answer was rejected, shown on its next request so a retry knows what to fix.
        val feedback = ConcurrentHashMap<Int, String>()
        val requests = AtomicInteger()
        // Batches and their page reducers share the same budget for model calls.
        val requestPermits = Semaphore(options.concurrency.coerceAtLeast(1))
        val counted: CompletionFn = { input ->
            requestPermits.withPermit {
                requests.incrementAndGet()
                complete(input)
            }
        }
        var error: String? = null
        val mutex = Mutex()
        val context =
            if (queryContext.isBlank()) {
                ""
            } else {
                "\n\n" +
                    PromptTemplates.render(
                        "review-summary-query.md",
                        mapOf("query" to queryContext.clipLine(2_000)),
                    )
            }
        val custom =
            instructions
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { "\n\nUser instructions for this summary generation:\n$it" }
                .orEmpty()
        val leafSystem = evidence.leafSystem(start.tree, focus) + context + custom
        val branchSystem = evidence.branchSystem(focus) + context + custom
        val topicSystem = evidence.branchSystem("") + "\n\n" + TOPIC_SUMMARY_GUIDANCE + summaryFocusLine(focus) + context + custom

        suspend fun progress() =
            onProgress(
                nodeIds?.count { current.text(it) != null } ?: current.count,
                nodeIds?.size ?: current.total,
            )
        progress()
        while (true) {
            val ready = current.ready().filter { (nodeIds == null || it in nodeIds) && (tries[it] ?: 0) < options.attempts }.sorted()
            if (ready.isEmpty()) break
            val local = planLocalSummaries(current, ready, evidence::localSummary, reuseSingleChildren)
            if (local.isNotEmpty()) {
                mutex.withLock {
                    local.entries.chunked(ReviewSummaries.MAX_PER_CALL).forEach { batch ->
                        current = save(batch.associate { it.key to it.value })
                    }
                    progress()
                }
                continue
            }
            val asked = ready.map { current.tree[it] }
            asked.forEach { tries.merge(it.id, 1, Int::plus) }
            val batches =
                planSummaryWaveBatches(asked, options, evidence::size).map { batch ->
                    val system =
                        when (batch.kind) {
                            SummaryBatchKind.LEAF -> leafSystem
                            SummaryBatchKind.BRANCH -> branchSystem
                            SummaryBatchKind.TOPIC_BRANCH -> topicSystem
                        }
                    batch.nodes to system
                }

            suspend fun processBatch(
                batch: List<SummaryNode>,
                system: String,
            ) {
                val texts =
                    try {
                        request(system, branchSystem, batch, current, counted, feedback, onToolCall)
                    } catch (e: LlmTruncatedException) {
                        if (batch.size > 1) {
                            LOG.debug("Summary output truncated; retrying in halves", e)
                            // Save each successful half immediately, even if a later half fails or is cancelled.
                            for (part in batch.chunked((batch.size + 1) / 2)) processBatch(part, system)
                            return
                        }
                        // A singleton cannot shrink; let the outer loop consume its remaining attempts.
                        LOG.warn("Summary request failed", e)
                        mutex.withLock { error = e.message ?: e.javaClass.simpleName }
                        emptyMap()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: LlmContextLimitException) {
                        // The configured window will reject the same request on every attempt.
                        throw e
                    } catch (e: LlmApiException) {
                        // The server rejected the request; the next one would fail the same way.
                        throw e
                    } catch (e: Exception) {
                        LOG.warn("Summary request failed", e)
                        mutex.withLock { error = e.message ?: e.javaClass.simpleName }
                        emptyMap()
                    }
                if (texts.isNotEmpty()) {
                    mutex.withLock {
                        current = save(texts)
                        progress()
                    }
                }
            }
            forEachConcurrently(batches, options.concurrency) { (batch, system) -> processBatch(batch, system) }
            // Missing nodes remain eligible until their attempt budget is spent, even after an empty wave.
        }
        val complete = nodeIds?.all { current.text(it) != null } ?: current.complete
        return ReviewSummaryRun(current, requests.get(), error.takeIf { !complete })
    }

    private fun cut(node: SummaryNode): Boolean = evidence.size(node) > options.patchChars

    /**
     * Answers by node id; nodes the model skipped, answered twice or with an uncited claim are left for the next wave, and
     * [feedback] records why for their next request.
     */
    private suspend fun request(
        system: String,
        branchSystem: String,
        batch: List<SummaryNode>,
        summaries: ReviewSummaries,
        counted: CompletionFn,
        feedback: MutableMap<Int, String>,
        onToolCall: suspend (ToolCallEvent) -> Unit,
    ): Map<Int, Summary> {
        if (batch.size == 1 && batch.single().children.isEmpty()) {
            val node = batch.single()
            evidence.pages(node, options.patchChars)?.let { pages ->
                return mapOf(
                    node.id to pageReducer.summarize(system, branchSystem, node.location, evidence.evidenceKind(node), pages, counted),
                )
            }
        }
        val user =
            ReviewSummaryCodec.encode(
                batch.mapIndexed { index, node ->
                    item(index + 1, node, summaries, feedback[node.id])
                },
            )
        val answer =
            if (batch.any(::cut) && readTool != null) {
                val reply =
                    ToolChatRunner(counted, listOf(readTool), maxToolRounds = options.maxToolRounds, maxContextChars = maxContextChars)
                        .run(listOf(LlmMessage.system(system), LlmMessage.user("$user\n\n$JSON_ONLY")), onToolCall)
                        .reply
                parseJsonObjectLeniently(reply)
                    ?: throw IllegalStateException("The summary answer is not a JSON object: ${reply.take(200)}")
            } else {
                completeJson(
                    counted,
                    system,
                    user,
                    ReviewSummaryCodec.schema(batch.size),
                    maxTokens = 4096 + 768 * batch.size,
                    retryTruncated = batch.size == 1,
                )
            }
        val decoded = ReviewSummaryCodec.decode(answer, batch.map { node -> citations(node, summaries) })
        batch.forEachIndexed { index, node ->
            when (val problem = decoded.problems[index + 1]) {
                null ->
                    if (index + 1 in decoded.summaries) {
                        feedback.remove(node.id)
                    } else {
                        feedback[node.id] =
                            "Missing usable summary for id ${index + 1}; return every required_output_id with nonempty segments."
                    }
                else -> feedback[node.id] = problem
            }
        }
        return decoded.summaries.mapKeys { (position, _) -> batch[position - 1].id }
    }

    /** How a node's answer may cite: its own evidence lines for a leaf, its children's claims for a branch. */
    private fun citations(
        node: SummaryNode,
        summaries: ReviewSummaries,
    ): Citations =
        if (node.children.isEmpty()) {
            Citations.Lines(evidence.rows(node), evidence.changedRows(node))
        } else {
            Citations.Children(node.children.map { summaries.summary(it)?.claims.orEmpty() })
        }

    /** What the model sees of one node: a leaf's numbered evidence, or a branch's children with their claims, and why its last answer was [rejected]. */
    private fun item(
        position: Int,
        node: SummaryNode,
        summaries: ReviewSummaries,
        rejected: String?,
    ) = JsonObject().apply {
        addProperty("id", position)
        addProperty("kind", node.requestKind)
        evidence.evidenceKind(node)?.let { addProperty("evidence_kind", it) }
        if (node.isTopicBranch) {
            addProperty("topic_path", node.path)
        } else {
            addProperty("location", node.location)
        }
        if (node.children.isEmpty()) {
            evidence.describe(node, this, options.patchChars)
        } else {
            addProperty("files", node.files.size)
            evidence.describeBranch(node, this)
            add(
                "children",
                JsonArray().apply {
                    node.children.forEachIndexed { index, id ->
                        val child = summaries.tree[id]
                        add(
                            JsonObject().apply {
                                addProperty("child", "C${index + 1}")
                                addProperty("kind", child.requestKind)
                                evidence.evidenceKind(child)?.let { addProperty("evidence_kind", it) }
                                if (child.isTopicBranch) addProperty("topic_path", child.path)
                                addProperty("label", child.label)
                                summaries.summary(id)?.let { add("claims", it.claimsJson(index, labeled = true)) }
                            },
                        )
                    }
                },
            )
        }
        rejected?.let { addProperty("previous_answer_rejected", it) }
    }
}

private val SummaryNode.requestKind: String
    get() = if (isTopicBranch && kind == SummaryKind.DIRECTORY) "topic" else kind.id

private val TOPIC_SUMMARY_GUIDANCE = PromptTemplates.load("review-topic-summary.md")

/** The [summariesReply] hint for a topic summaries run, whose unsummarized topics show in Hierarchy rather than the Summaries card. */
internal const val TOPIC_SUMMARIES_MISSING = "Topics without summaries show file names in Hierarchy. Click Fill summaries to continue."

/** The [summariesReply] hint for a grouping summaries run, whose unsummarized groups show in Hierarchy rather than the Summaries card. */
internal const val GROUPING_SUMMARIES_MISSING = "Groups without summaries show file names in Hierarchy. Click Fill summaries to continue."

/**
 * The report of a summaries run, written by code: the root summary, or what is still missing and why.
 * [empty] answers a tree without files; [missing] tells where unsummarized nodes show.
 */
internal fun summariesReply(
    run: ReviewSummaryRun,
    empty: String = "There are no changed files to summarize.",
    missing: String = "They show their names in the Summaries card.",
): String {
    val summaries = run.summaries
    val requests = "${run.requests} request${if (run.requests == 1) "" else "s"}"
    if (summaries.total == 0) return empty
    if (summaries.complete) return "${summaries.text(summaries.tree.root.id)}\n\n[${summaries.total} summaries · $requests]"
    return "Summarized ${summaries.count} of ${summaries.total} tree nodes with $requests.\n\n[No summary for " +
        "${summaries.missing().size} nodes. " +
        "$missing${run.error?.let { " Last failure: ${it.take(300)}" } ?: ""}]"
}

/** The [summariesReply] of a run that left summaries missing; null when it completed or had no files to summarize. */
internal fun incompleteSummariesReport(
    run: ReviewSummaryRun,
    missing: String = "They show their names in the Summaries card.",
): String? = if (run.summaries.total == 0 || run.summaries.complete) null else summariesReply(run, missing = missing)
