package dev.insight.codereview

import dev.insight.review.ReviewSource
import dev.insight.review.ReviewTopics
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.countStat
import dev.insight.review.ui.tileCount

/** The tile stats of [topics]: nothing before the first symbol is classified. */
internal fun deepTopicStats(topics: ReviewTopics?): List<ReviewTileStat> {
    val current = topics ?: return emptyList()
    if (current.labels.isEmpty()) return emptyList()
    return listOf(
        countStat(
            current.labels.values
                .distinct()
                .size,
            "topic",
        ),
        ReviewTileStat("${tileCount(current.labels.size)} / ${tileCount(current.files.size)}", "symbols classified"),
    )
}

/** The line above the card: the scope, then the extraction notice or else the last [status]; null when both are empty. */
internal fun deepTopicsStatusLine(
    scopeLabel: String?,
    extracting: Boolean,
    status: String?,
): String? =
    listOfNotNull(
        scopeLabel?.takeIf { it.isNotBlank() },
        if (extracting) "Extracting PSI symbols…" else status,
    ).joinToString(" · ").ifEmpty { null }

/**
 * [base] with the saved topics of atoms it does not label yet assigned; a saved topic that is no longer valid is skipped.
 * The reason of each restored entry is recorded in [reasons].
 */
internal fun restoreSavedTopics(
    base: ReviewTopics,
    saved: Map<String, DeepTopicEntry>,
    reasons: MutableMap<String, String>,
): ReviewTopics {
    var restored = base
    for ((path, entry) in saved) {
        if (path in restored.labels) continue
        restored = runCatching { restored.assign(path, entry.topic) }.getOrDefault(restored)
        if (path in restored.labels) entry.reason?.let { reasons[path] = it }
    }
    return restored
}

/** [current] and [reasons] extended by the [derived] import topics, unchanged when there are none. */
internal fun withDerivedTopics(
    current: ReviewTopics,
    units: List<ReviewSource>,
    reasons: Map<String, String>,
    derived: Map<String, DeepTopicDerivation>,
): Pair<ReviewTopics, Map<String, String>> {
    if (derived.isEmpty()) return current to reasons
    return ReviewTopics(units, current.labels + derived.mapValues { it.value.label }) to
        (reasons + derived.mapValues { it.value.reason })
}

/** Saved entries of the project files [extraction]'s imports resolve to, other than the files it shows. */
internal fun importedEntries(
    core: DeepTopicsIndexCore,
    extraction: DeepTopicExtraction,
): Map<String, List<Pair<String, String>>> {
    val targets =
        extraction.imports
            .flatMap { unit -> unit.imports.mapNotNull { it.target?.absolutePath } }
            .filterTo(LinkedHashSet()) { it !in extraction.fileUnits }
    return targets
        .mapNotNull { path ->
            core
                .entries(path)
                ?.entries
                ?.map { it.qualifiedName to it.topic }
                ?.takeIf { it.isNotEmpty() }
                ?.let { path to it }
        }.toMap()
}

private fun Throwable.describe(): String = message ?: javaClass.simpleName

internal fun extractionFailureMessage(e: Throwable) = "Could not extract symbols: ${e.describe()}"

internal fun modelUnusableStatus(e: Throwable) = "The model could not be used: ${e.describe()} Check Insight Chat settings."

internal fun classificationFailedStatus(e: Throwable) = "Classification failed: ${e.describe()}"

internal fun lastFailureStatus(error: String?): String? = error?.let { "Last failure: ${it.take(300)}" }

internal fun classifyingProgressStatus(
    done: Int,
    total: Int,
) = "Classifying… $done of $total symbols"

internal fun classifyingStartStatus(remaining: Int) = "Classifying $remaining symbols…"

/** The share of [total] that is [done]; complete when there is nothing to do. */
internal fun progressFraction(
    done: Int,
    total: Int,
): Double = if (total == 0) 1.0 else done.toDouble() / total

internal fun summarizingProgressStatus(
    done: Int,
    total: Int,
) = "Summarizing topics… $done of $total summaries"

internal fun topicSummariesFailedStatus(e: Throwable) = "Topic summaries failed: ${e.describe()}"
