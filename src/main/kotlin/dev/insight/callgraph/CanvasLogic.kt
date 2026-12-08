package dev.insight.callgraph

import dev.insight.enrichment.CanvasData
import dev.insight.enrichment.CanvasLine
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind

// Swing-free decisions of the canvas panel and reading view.

/** [start] is the first function in the result, followed by every function it reaches through calls, breadth first. */
internal fun reachableThroughCalls(
    graph: CallGraph,
    start: Int,
    checkCanceled: () -> Unit = {},
): List<Int> {
    val calls =
        graph.edges
            .filter { it.kind == RelationKind.CALL }
            .groupBy({ it.caller }, { it.callee })
    val seen = linkedSetOf(start)
    val queue = ArrayDeque(listOf(start))
    while (queue.isNotEmpty()) {
        checkCanceled()
        calls[queue.removeFirst()].orEmpty().forEach { if (seen.add(it)) queue.add(it) }
    }
    return seen.toList()
}

/** The id in [graph] of the function [old] stood for in an earlier build: same file, name, container and kind. */
internal fun matchingNodeId(
    graph: CallGraph,
    old: CallGraphNode,
): Int? =
    graph.nodes
        .firstOrNull { it.filePath == old.filePath && it.name == old.name && it.container == old.container && it.kind == old.kind }
        ?.id

/** The status line shown once a canvas has been generated. */
internal fun canvasSummary(data: CanvasData): String {
    if (data.document.lines.isEmpty()) return "No function source is available in this scope."
    val failures =
        if (data.failures > 0) " · ${data.failures} model requests failed; source remains available. Generate again to retry." else ""
    return "${data.topics.size} topics · ${data.document.lines.size} source lines$failures"
}

/** Source lines of the topic at [selected], in the order of its ranges; empty when there is none. */
internal fun selectedTopicLines(
    data: CanvasData?,
    selected: Int,
): List<CanvasLine> {
    val value = data ?: return emptyList()
    val topic = value.topics.getOrNull(selected) ?: return emptyList()
    return topic.ranges.flatMap { range -> (range.start..range.end).mapNotNull { value.document.lines.getOrNull(it) } }
}

/** Number of topic path levels (separated by `>`) shown, at most [depth]; 1 without topics. */
internal fun shownLevels(
    paths: List<String>,
    depth: Int,
): Int = paths.maxOfOrNull { it.split('>').size }?.coerceAtMost(depth) ?: 1

/** Topic indices by path prefix, for every prefix of up to [levels] levels, in order of first appearance. */
internal fun topicGroups(
    paths: List<String>,
    levels: Int,
): Map<String, List<Int>> {
    val groups = linkedMapOf<String, MutableList<Int>>()
    paths.forEachIndexed { index, path ->
        val parts = path.split('>')
        for (level in 1..minOf(levels, parts.size)) groups.getOrPut(parts.take(level).joinToString(">")) { mutableListOf() }.add(index)
    }
    return groups
}

/** A vertical span of a topic: [top] to [bottom] pixels, owned by the topic at [index]. */
internal data class TopicSpan(
    val top: Int,
    val bottom: Int,
    val index: Int,
)

/** Spans sorted by top, with overlapping or touching ones joined; a joined span keeps the first one's topic. */
internal fun mergeSpans(spans: List<TopicSpan>): List<TopicSpan> {
    val merged = mutableListOf<TopicSpan>()
    for (span in spans.sortedBy { it.top }) {
        val last = merged.lastOrNull()
        if (last != null && span.top <= last.bottom) {
            merged[merged.lastIndex] = TopicSpan(last.top, maxOf(last.bottom, span.bottom), last.index)
        } else {
            merged += span
        }
    }
    return merged
}

/** Breaks [text] into lines no wider than [width] as measured by [measure]; a single word is never split. */
internal fun wrapText(
    text: String,
    width: Int,
    measure: (String) -> Int,
): List<String> =
    text.lines().flatMap { paragraph ->
        val result = mutableListOf<String>()
        var line = ""
        paragraph.split(' ').forEach { word ->
            if (line.isNotEmpty() && measure("$line $word") > width) {
                result += line
                line = word
            } else {
                line = if (line.isEmpty()) word else "$line $word"
            }
        }
        result + line
    }
