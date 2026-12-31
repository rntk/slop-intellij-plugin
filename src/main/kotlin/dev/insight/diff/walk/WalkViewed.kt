package dev.insight.diff.walk

import dev.insight.model.reviewFingerprint

/** The review's viewed marks as the Walkthrough reads and changes them: one change at a time, or whole files as every other view does. */
internal class WalkViewedMarks(
    val isViewed: (WalkHunk) -> Boolean,
    val setHunks: (hunkIds: List<String>, viewed: Boolean) -> Unit,
    val setFiles: (paths: List<String>, viewed: Boolean) -> Unit,
)

/**
 * What a saved viewed mark of each of [hunks] is keyed by, by hunk id: its file and rows but not its line numbers, so a mark
 * outlives edits elsewhere in the file and is dropped once the change itself is edited. Equal changes of one file count apart.
 */
internal fun walkViewedKeys(hunks: List<WalkHunk>): Map<String, String> {
    val seen = HashMap<String, Int>()
    return hunks.associate { hunk ->
        val key = reviewFingerprint("viewed-hunk", hunk.path, hunk.previousPath.orEmpty(), hunk.fileStatus, hunk.rowsBody())
        val nth = seen.merge(key, 1, Int::plus)!!
        hunk.id to if (nth == 1) key else reviewFingerprint(key, nth.toString())
    }
}

/** Hunks in the order a reader meets them under [step]; null for those in no step yet. */
internal data class WalkSection(
    val step: WalkStep?,
    val hunks: List<String>,
)

/** Every hunk of this walkthrough once, under the step it belongs to most, in step order; hunks in no step come last. */
internal fun Walkthrough.readingOrder(): List<WalkSection> {
    val byStep = LinkedHashMap<String, MutableList<String>>()
    val seen = HashSet<String>()
    steps.forEach { step ->
        step.hunks.forEach { id ->
            if (hunk(id) != null && primaryStep(id)?.id == step.id && seen.add(id)) byStep.getOrPut(step.id) { mutableListOf() } += id
        }
    }
    val loose = hunks.map { it.id }.filter { it !in seen }
    return steps.mapNotNull { step -> byStep[step.id]?.let { WalkSection(step, it) } } +
        listOfNotNull(loose.takeIf { it.isNotEmpty() }?.let { WalkSection(null, it) })
}
