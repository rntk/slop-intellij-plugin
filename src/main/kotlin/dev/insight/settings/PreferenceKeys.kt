package dev.insight.settings

import dev.insight.codereview.CODE_WALL_LABELS
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.review.ReviewVocabulary

/**
 * `PropertiesComponent` keys; all plugins share that namespace, so every key carries the plugin id.
 *
 * Every key a call site can build is registered here, which is what the Storage page lists.
 */
internal object PreferenceKeys {
    const val PREFIX = "dev.insight.workbench."

    fun startPipelines(canvasTitle: String) = "${PREFIX}${canvasTitle.replace(" ", "")}.startPipelines"

    fun wallMode(wallId: String) = "${PREFIX}wall.$wallId.mode"

    const val ERROR_HANDLING_IGNORE_PATTERNS = "${PREFIX}errorHandling.ignorePatterns"

    internal data class KnownPreference(
        val key: String,
        val label: String,
        val description: String,
    )

    fun allProjectPreferences(): List<KnownPreference> =
        listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE).map {
            KnownPreference(
                startPipelines(it.canvasTitle),
                "${it.canvasTitle} start pipelines",
                "Remembered pipeline checkboxes on the ${it.canvasTitle} Start page",
            )
        } +
            KnownPreference(
                ERROR_HANDLING_IGNORE_PATTERNS,
                "Constructs ignore patterns",
                "Gitignore-style path ignore rules for the Constructs view",
            )

    fun allApplicationPreferences(): List<KnownPreference> =
        listOf(DIFFS_WALL_LABELS to ReviewVocabulary.DIFF, CODE_WALL_LABELS to ReviewVocabulary.CODE).map { (labels, vocabulary) ->
            KnownPreference(
                wallMode(labels.id),
                "${vocabulary.wallName} view mode",
                "Last selected view mode (Cards or Skim) for ${vocabulary.wallName}",
            )
        }
}
