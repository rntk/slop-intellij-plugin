package dev.insight.diff.walk

/**
 * Where a scoped walkthrough starts: the [hunks] the reader picked, in diff order, and how many links away from them ([hops])
 * the run follows causes and effects. [label] names the pick, such as `Function render · Foo.kt`; [path], [lines] and [before]
 * keep the picked lines (on the old side when [before]) as a hint for the model, null when a whole hunk or file diff was picked.
 */
data class WalkScope(
    val label: String,
    val hunks: List<String>,
    val hops: Int = DEFAULT_HOPS,
    val path: String? = null,
    val lines: IntRange? = null,
    val before: Boolean = false,
) {
    init {
        require(hunks.isNotEmpty() && hops >= 0)
    }

    /** Identifies the pick within one diff revision: the same hunks and lines give the same scoped walkthrough. */
    val key: String get() = hunks.joinToString(",") + (lines?.let { "@${if (before) "old" else "new"}:${it.first}-${it.last}" } ?: "")

    /** The picked lines as `path:10-20 (after)`, or null without lines. */
    val linesText: String? get() =
        lines?.let { range ->
            val where = if (range.first == range.last) "${range.first}" else "${range.first}-${range.last}"
            "$path:$where (${if (before) "before" else "after"})"
        }

    companion object {
        /** Causes of the pick and their causes, effects and their effects: enough for "rename → call sites → tests". */
        const val DEFAULT_HOPS = 2
    }
}

/**
 * The hunks of [path] among [hunks] that a pick of [lines] touches, on the old side when [before]: every hunk of the file
 * when [lines] is null, else those whose lines overlap (a side without lines anchors on its start line, as git's `+N,0`
 * does). A whole-file hunk matches any lines. Empty when the lines are unchanged context outside every hunk.
 */
fun walkScopeHunks(
    hunks: List<WalkHunk>,
    path: String,
    lines: IntRange?,
    before: Boolean,
): List<WalkHunk> {
    val ofFile = hunks.filter { it.path == path }
    if (lines == null) return ofFile
    return ofFile.filter { hunk ->
        if (hunk.wholeFile) return@filter true
        val start = if (before) hunk.oldStart else hunk.newStart
        val count = if (before) hunk.oldCount else hunk.newCount
        val span = if (count == 0) maxOf(start, 1).let { it..it } else start until start + count
        span.first <= lines.last && lines.first <= span.last
    }
}

/**
 * Link distance from [from] to every hunk it reaches: a link joins its ends, and a step (not the unlinked one) joins its
 * root to each of its hunks. Hunks of [from] that are not in this walkthrough are ignored.
 */
fun Walkthrough.distancesFrom(from: Collection<String>): Map<String, Int> {
    val next = HashMap<String, MutableSet<String>>()

    fun join(
        a: String,
        b: String,
    ) {
        if (a == b) return
        next.getOrPut(a) { LinkedHashSet() } += b
        next.getOrPut(b) { LinkedHashSet() } += a
    }
    links.forEach { join(it.from, it.to) }
    steps.filter { it.kind != WalkStepKind.UNLINKED }.forEach { step -> step.hunks.forEach { join(step.rootHunk, it) } }
    val distance = LinkedHashMap<String, Int>()
    val queue = ArrayDeque<String>()
    from.filter { hunk(it) != null }.forEach { if (distance.putIfAbsent(it, 0) == null) queue += it }
    while (queue.isNotEmpty()) {
        val id = queue.removeFirst()
        val d = distance.getValue(id)
        next[id]?.forEach { if (distance.putIfAbsent(it, d + 1) == null) queue += it }
    }
    return distance
}

/**
 * This walkthrough cut to what [scope] reaches within [maxHops] links (any distance when null): only those hunks, the steps
 * showing them (a step whose root is cut starts at its first kept hunk), the links between them, and the unlinked step's
 * kept hunks. The result carries [scope]; its coverage counts only the kept hunks.
 */
fun Walkthrough.scopedTo(
    scope: WalkScope,
    maxHops: Int? = scope.hops,
): Walkthrough {
    val distance = distancesFrom(scope.hunks)
    val kept = distance.filterValues { maxHops == null || it <= maxHops }.keys
    val keptSteps =
        steps.mapNotNull { step ->
            val shown = step.hunks.filter { it in kept }
            when {
                shown.isEmpty() -> null
                step.rootHunk in kept -> step.copy(hunks = shown, notes = step.notes.filterKeys { it in kept })
                else -> step.copy(rootHunk = shown.first(), hunks = shown, notes = step.notes.filterKeys { it in kept })
            }
        }
    return copy(
        hunks = hunks.filter { it.id in kept },
        steps = keptSteps,
        links = links.filter { it.from in kept && it.to in kept },
        status = status.filterKeys { it in kept },
        triage = triage?.filterKeys { it in kept },
        scope = scope,
    )
}
