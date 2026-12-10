package dev.insight.review.atoms

/** A unit or one sentence of its summary, identified by [segment]. */
internal data class AtomRef(
    val entry: AtomEntry,
    val segment: Int?,
) {
    val unit: AtomUnit get() = entry.unit
}
