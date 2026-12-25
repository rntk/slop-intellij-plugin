package dev.insight.model

import dev.insight.agent.SourceSide

/** Immutable review evidence, independent of PSI, graph construction and the Git plugin. */
data class ReviewFile(
    override val path: String,
    override val absolutePath: String,
    override val previousPath: String?,
    val status: String,
    override val patch: String,
    override val fingerprint: String,
    override val before: String? = null,
    override val after: String? = null,
    val beforeLabel: String = "Before",
    val afterLabel: String = "Working tree",
    /** Whether the after side is the current checkout; a comparison of two revisions is not, so Git actions must not touch it. */
    val workingTree: Boolean = true,
    /** The sides were readable but left out to keep a large change within the text budget; [patch] is still complete. */
    val textOmitted: Boolean = false,
    /** The [fingerprint] this file has with its full text, when [textOmitted] makes that differ. */
    private val fullTextFingerprint: String? = null,
) : PatchSource {
    override val contentFingerprint: String get() = fullTextFingerprint ?: fingerprint

    override val facts: List<String> get() = listOfNotNull(status, previousPath?.let { "renamed from $it" })

    /** Deleted files have an empty after side; their complete source is on the before side. */
    override val fullFileText: String? get() = if (status == "deleted") before else after

    /** The side a pick of the whole file refers to: after, unless only the before side can exist. */
    internal val defaultSide: SourceSide get() = if (after != null || textOmitted) SourceSide.AFTER else SourceSide.BEFORE

    /** Whether [fullFileText] is the file as it is now in the checkout, so a line of it can be opened there. */
    internal fun isCurrentCheckout(): Boolean = workingTree && status != "deleted"

    // Swing tree renderers call toString before applying their custom label.
    override fun toString(): String = path.substringAfterLast('/')
}
