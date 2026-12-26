package dev.insight.codereview

import dev.insight.model.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics

/** The atoms one extraction found and what is derived from them alone; answers never change it. */
internal class DeepTopicUnits private constructor(
    /** The classified atoms, without the import blocks. */
    val all: List<DeepTopicSource>,
    /** Every declaration of the shown files by absolute path, which the index matches saved entries against. */
    val declarations: Map<String, List<DeepTopicSource>>,
    val outlinedFiles: Set<String>,
    imports: List<DeepTopicSource>,
    /** Absolute paths of the files shown whole, not as one targeted symbol. */
    val wholeFiles: Set<String>,
) {
    constructor(extraction: DeepTopicExtraction, wholeFileScope: Boolean) : this(
        extraction.units,
        extraction.fileUnits,
        extraction.outlinedFiles,
        extraction.imports,
        if (wholeFileScope) extraction.fileUnits.keys else emptySet(),
    )

    /** [all] and the import blocks shown beside them, whose topics are derived from their labels, never classified. */
    val shown: List<DeepTopicSource> = all + imports
    val importGroups: List<List<DeepTopicSource>> = deepTopicImportGroups(imports)
    val byPath: Map<String, DeepTopicSource> = shown.associateBy { it.path }

    /** The summary tree of [shown], built once per extraction; answers only change its texts. */
    val reasonTree: ReviewSummaryTree by lazy(LazyThreadSafetyMode.NONE) { deepTopicReasonTree(shown) }

    companion object {
        val NONE = DeepTopicUnits(emptyList(), emptyMap(), emptySet(), emptyList(), emptySet())
    }
}

/** What Deep topics shows. Replaced as a whole, so that clearing it cannot forget a field. */
internal data class DeepTopicsState(
    val units: DeepTopicUnits = DeepTopicUnits.NONE,
    val sourcesByPath: Map<String, ReviewSource> = emptyMap(),
    /** Null until the first extraction. */
    val topics: ReviewTopics? = null,
    /** Why each atom has its topic, by atom path. */
    val reasons: Map<String, String> = emptyMap(),
    /** Saved `(qualified name, topic)` entries of imported project files outside the view, by absolute path. */
    val importedTopics: Map<String, List<Pair<String, String>>> = emptyMap(),
    /** Summaries of the shown topics and subtopics, kept where a topic and everything beneath it is unchanged. */
    val topicSummaries: ReviewSummaries? = null,
) {
    /** Shows [extraction], keeping the labels of unchanged atoms and restoring the [saved] topics of the others. */
    fun extracted(
        extraction: DeepTopicExtraction,
        wholeFileScope: Boolean,
        saved: Map<String, DeepTopicEntry>,
        imported: Map<String, List<Pair<String, String>>>,
    ): DeepTopicsState {
        val restoredReasons = HashMap(reasons)
        val restored = restoreSavedTopics(deepTopicsFor(extraction.units, topics), saved, restoredReasons)
        restoredReasons.keys.retainAll(restored.labels.keys)
        return copy(
            units = DeepTopicUnits(extraction, wholeFileScope),
            topics = restored,
            reasons = restoredReasons,
            importedTopics = imported,
        )
    }

    /** One answer of a run; a [topic] that is no longer valid keeps the known ones. */
    fun classified(
        path: String,
        topic: String,
        reason: String?,
    ): DeepTopicsState =
        copy(
            topics = topics?.let { known -> runCatching { known.assign(path, topic) }.getOrDefault(known) },
            reasons = if (reason == null) reasons else reasons + (path to reason),
        )
}
