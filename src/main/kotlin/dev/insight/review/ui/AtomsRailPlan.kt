package dev.insight.review.ui

import dev.insight.InsightBundle
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.TopicOutline
import dev.insight.review.TopicRailSummaries
import dev.insight.review.TreeRailMode
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.topicOutline
import dev.insight.review.topicReadingSummaries
import dev.insight.review.ui.DocumentColumnsPanel.RailItem

internal class AtomsRailPlan(
    val outline: TopicOutline,
    val depth: Int,
    val items: List<RailItem>,
    val fileSummaries: Map<String, String>,
)

private const val MAX_RAIL_LEVELS = 3

/**
 * Plans the document from a snapshot of the file marks. Mixed marks stay visible in the unviewed filter. With
 * [AtomGrouping.ATOM_TOPICS], the files keep their topic order and the rail cards stand beside the [atomEntries] each file
 * shows, from [AtomsContent.atomTopics].
 */
internal fun atomsRailPlan(
    card: AtomsContent,
    showOnlyUnviewed: Boolean,
    marks: Map<String, Boolean?>,
    atomEntries: (String) -> List<AtomEntry> = { emptyList() },
): AtomsRailPlan {
    val files = if (showOnlyUnviewed) card.files.filter { marks[it.path] != true } else card.files
    val paths = files.mapTo(hashSetOf()) { it.path }
    val topics = ReviewTopics(files, card.topics.labels.filterKeys { it in paths })
    val outline = topicOutline(topics)
    val shared = card.reviewSummaries ?: ReviewSummaries(ReviewSummaryTree(emptyList()))
    val reading =
        if (card.reviewSummaries != null || card.topicSummaries != null) {
            topicReadingSummaries(card.topicSummaries ?: ReviewSummaries(buildTopicSummaryTree(topics)), shared)
        } else {
            null
        }
    val fileSummaries = if (reading != null) reading.fileTexts + shared.fileTexts else emptyMap()
    if (card.grouping == AtomGrouping.ATOM_TOPICS) {
        val rail = atomTopicRail(outline.files, atomEntries, card.atomTopics)
        return AtomsRailPlan(outline, rail.depth, rail.items, fileSummaries)
    }
    if (topics.labels.isEmpty()) return AtomsRailPlan(outline, 0, emptyList(), fileSummaries)

    val depth = maxOf(minOf(outline.depth, MAX_RAIL_LEVELS), if (outline.pending != null) 1 else 0)
    val mode = if (card.grouping == AtomGrouping.GROUPING) TreeRailMode.GROUPING else TreeRailMode.TOPICS
    val items =
        topicDocumentRailItems(
            outline,
            depth,
            mode,
            TopicRailSummaries(reading, shared, ignoreBlank = true),
            InsightBundle.message(if (mode == TreeRailMode.GROUPING) "atoms.preview.summary.group" else "atoms.preview.summary.topic"),
            pendingTooltip = InsightBundle.message("atoms.rail.pending.tooltip", card.grouping.label),
        )
    return AtomsRailPlan(outline, depth, items, fileSummaries)
}

/** One atom on the page, in document order: its file's section [section], the file's [path], and the unit's [entry]. */
internal class AtomRailSlot(
    val section: Int,
    val path: String,
    val entry: AtomEntry,
    /** The levels of the unit's topic; null while it awaits one. */
    val levels: List<String>?,
)

/** What an atom topic card stands beside: [slots], consecutive on the page, from the first one's block to the last one's. */
internal class AtomTopicSpan(
    val slots: List<AtomRailSlot>,
) {
    val first: AtomRailSlot get() = slots.first()
    val last: AtomRailSlot get() = slots.last()

    /** The units of each file the card spans, in document order. */
    val entriesByPath: Map<String, List<AtomEntry>>
        get() = slots.groupBy({ it.path }, { it.entry })
}

internal class AtomTopicRail(
    val depth: Int,
    val items: List<RailItem>,
)

/**
 * Rail cards for atom topics, as Topics places them beside files but beside atoms: for each topic level, every run of
 * consecutive atoms on the page whose topic shares that level's prefix gets one card spanning exactly their blocks
 * ([RailItem.anchor] is their [AtomTopicSpan]). Runs continue from one file into the next, but not across a file showing
 * no atoms. Atoms awaiting a topic get placeholder cards at the innermost level. No labels at all leave the rail empty.
 */
internal fun atomTopicRail(
    files: List<ReviewSource>,
    entries: (String) -> List<AtomEntry>,
    labels: Map<String, String>,
): AtomTopicRail {
    val segments = mutableListOf<List<AtomRailSlot>>()
    var current = mutableListOf<AtomRailSlot>()
    files.forEachIndexed { section, file ->
        val shown = entries(file.path)
        if (shown.isEmpty()) {
            if (current.isNotEmpty()) segments += current
            current = mutableListOf()
        }
        for (entry in shown) {
            current += AtomRailSlot(section, file.path, entry, labels[entry.unit.key]?.split(" > "))
        }
    }
    if (current.isNotEmpty()) segments += current
    val slots = segments.flatten()
    val labeledDepth = slots.maxOfOrNull { it.levels?.size ?: 0 } ?: 0
    if (labeledDepth == 0) return AtomTopicRail(0, emptyList())
    val depth = minOf(labeledDepth, MAX_RAIL_LEVELS)
    val order = slots.withIndex().associate { (index, slot) -> slot to index }
    val summaryLabel = InsightBundle.message("atoms.preview.summary.topic")
    val items = mutableListOf<Pair<Int, RailItem>>()

    fun card(
        run: List<AtomRailSlot>,
        level: Int,
    ): RailItem {
        val first = run.first()
        val id = "${first.path}#${first.entry.unit.id}"
        val levels = first.levels
        val key = if (levels == null) "atom-pending:$id" else "atom:$level:$id"
        return RailItem(
            key = key,
            name = "${TreeRailMode.TOPICS.singular}:$key",
            title = levels?.get(level) ?: InsightBundle.message("atoms.topics.pending"),
            family = levels?.first(),
            level = level,
            first = first.section,
            last = run.last().section,
            tooltip = levels?.take(level + 1)?.joinToString(" > ") ?: InsightBundle.message("atoms.topics.pending.tooltip"),
            placeholder = levels == null,
            summaryLabel = summaryLabel,
            countText = pluralCount(run.size, "atom"),
            anchor = AtomTopicSpan(run),
        )
    }

    for (segment in segments) {
        for (level in 0 until depth) {
            // A unit's key at a level: its topic's prefix through that level, or the pending marker at the innermost level.
            fun keyOf(slot: AtomRailSlot): Any? {
                val levels = slot.levels ?: return PENDING.takeIf { level == depth - 1 }
                return levels.takeIf { it.size > level }?.take(level + 1)?.map { it.lowercase() }
            }
            var start = 0
            while (start < segment.size) {
                val key = keyOf(segment[start])
                var end = start + 1
                while (end < segment.size && keyOf(segment[end]) == key) end++
                if (key != null) {
                    val run = segment.subList(start, end).toList()
                    items += order.getValue(run.first()) to card(run, level)
                }
                start = end
            }
        }
    }
    return AtomTopicRail(depth, items.sortedWith(compareBy({ it.first }, { it.second.level })).map { it.second })
}

private val PENDING = Any()
