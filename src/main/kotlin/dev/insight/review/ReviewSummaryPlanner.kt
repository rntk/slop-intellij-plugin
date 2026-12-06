package dev.insight.review

import java.util.UUID

internal enum class SummaryBatchKind { LEAF, BRANCH, TOPIC_BRANCH }

internal data class SummaryRequestBatch(
    val kind: SummaryBatchKind,
    val nodes: List<SummaryNode>,
)

/**
 * Resolves ready nodes that need no model request: leaves with a local [Summary] from [localSummary], and branches whose
 * children all share identical prose and claims (when [reuseSingleChildren] is enabled).
 */
internal fun planLocalSummaries(
    summaries: ReviewSummaries,
    readyIds: List<Int>,
    localSummary: (SummaryNode) -> Summary?,
    reuseSingleChildren: Boolean = true,
): Map<Int, Summary> =
    readyIds
        .mapNotNull { id ->
            val node = summaries.tree[id]
            if (node.children.isEmpty()) return@mapNotNull localSummary(node)?.let { id to it }
            if (!reuseSingleChildren) return@mapNotNull null
            val children = node.children.map { summaries.summary(it)!! }
            val first = children.first()
            // Identical prose with identical segment boundaries can cite every child without another rewrite.
            if (children.all { child ->
                    child.segments.map { it.text } == first.segments.map { it.text } && child.claims == first.claims
                }
            ) {
                id to first.relay(children.size)
            } else {
                null
            }
        }.toMap()

/**
 * Leaves in order, so siblings share a request. Large leaves exceeding [ReviewSummaryOptions.patchChars] are placed
 * in singleton batches at the end.
 */
internal fun planLeafBatches(
    leaves: List<SummaryNode>,
    options: ReviewSummaryOptions,
    size: (SummaryNode) -> Int,
): List<List<SummaryNode>> {
    val batches = mutableListOf<List<SummaryNode>>()
    val cut = mutableListOf<List<SummaryNode>>()
    var batch = mutableListOf<SummaryNode>()
    var chars = 0
    for (node in leaves) {
        val nodeSize = size(node)
        if (nodeSize > options.patchChars) {
            cut += listOf(node)
            continue
        }
        if (batch.isNotEmpty() && (batch.size >= options.filesPerRequest || chars + nodeSize > options.batchChars)) {
            batches += batch
            batch = mutableListOf()
            chars = 0
        }
        batch += node
        chars += nodeSize
    }
    if (batch.isNotEmpty()) batches += batch
    return batches + cut
}

/**
 * Partitions a wave of ready nodes into ordered leaf, regular branch, and topic branch batches according to [options].
 */
internal fun planSummaryWaveBatches(
    nodes: List<SummaryNode>,
    options: ReviewSummaryOptions,
    size: (SummaryNode) -> Int,
): List<SummaryRequestBatch> {
    val (leaves, branches) = nodes.partition { it.children.isEmpty() }
    val (topics, otherBranches) = branches.partition { it.isTopicBranch }
    return planLeafBatches(leaves, options, size).map { SummaryRequestBatch(SummaryBatchKind.LEAF, it) } +
        otherBranches.chunked(options.foldersPerRequest).map { SummaryRequestBatch(SummaryBatchKind.BRANCH, it) } +
        topics.chunked(options.foldersPerRequest).map { SummaryRequestBatch(SummaryBatchKind.TOPIC_BRANCH, it) }
}

/**
 * Estimates how many model requests [ReviewSummarizer] will send for [summaries] by simulating waves with the shared
 * local-reuse and batching rules. Model-dependent retries, truncation splits, and multi-page reductions remain approximate.
 */
internal fun estimateSummaryRequests(
    summaries: ReviewSummaries,
    options: ReviewSummaryOptions,
    size: (SummaryNode) -> Int,
    localSummary: (SummaryNode) -> Summary? = { null },
    restartComplete: Boolean = true,
    nodeIds: Set<Int>? = null,
    reuseSingleChildren: Boolean = true,
    checkCanceled: () -> Unit = {},
): Int {
    val start = if (restartComplete && summaries.complete) ReviewSummaries(summaries.tree) else summaries
    if (start.tree.summarizable.isEmpty()) return 0
    var current = start
    var requests = 0
    val token = UUID.randomUUID().toString()
    while (true) {
        checkCanceled()
        val ready = current.ready().filter { nodeIds == null || it in nodeIds }.sorted()
        if (ready.isEmpty()) break
        val local = planLocalSummaries(current, ready, localSummary, reuseSingleChildren)
        if (local.isNotEmpty()) {
            local.entries.chunked(ReviewSummaries.MAX_PER_CALL).forEach { chunk ->
                checkCanceled()
                current = current.summarize(chunk.associate { it.key to it.value }, reuseSingleChildren)
            }
            continue
        }
        val asked = ready.map { current.tree[it] }
        requests += planSummaryWaveBatches(asked, options, size).size
        // Distinct placeholder prose prevents modeled siblings from matching each other during local-reuse checks.
        asked.chunked(ReviewSummaries.MAX_PER_CALL).forEach { chunk ->
            checkCanceled()
            current = current.summarize(chunk.associate { it.id to Summary.plain("$token:${it.id}") }, reuseSingleChildren)
        }
    }
    return requests
}

/** Convenience overload deriving [size] and [localSummary] from [evidence]. */
internal fun estimateSummaryRequests(
    summaries: ReviewSummaries,
    options: ReviewSummaryOptions,
    evidence: SummaryEvidence,
    restartComplete: Boolean = true,
    nodeIds: Set<Int>? = null,
    reuseSingleChildren: Boolean = true,
    checkCanceled: () -> Unit = {},
): Int =
    estimateSummaryRequests(
        summaries = summaries,
        options = options,
        size = evidence::size,
        localSummary = evidence::localSummary,
        restartComplete = restartComplete,
        nodeIds = nodeIds,
        reuseSingleChildren = reuseSingleChildren,
        checkCanceled = checkCanceled,
    )
