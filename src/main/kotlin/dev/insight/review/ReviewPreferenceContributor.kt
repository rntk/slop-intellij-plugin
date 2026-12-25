package dev.insight.review

import dev.insight.settings.PreferenceContributor
import dev.insight.settings.PreferenceKeys

/** The review Start pages' pipeline checkboxes and the Constructs view's ignore rules. */
internal class ReviewPreferenceContributor : PreferenceContributor {
    override fun projectPreferences(): List<PreferenceKeys.KnownPreference> =
        listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE).map {
            PreferenceKeys.KnownPreference(
                PreferenceKeys.startPipelines(it.canvasTitle),
                "${it.canvasTitle} start pipelines",
                "Remembered pipeline checkboxes on the ${it.canvasTitle} Start page",
            )
        } +
            PreferenceKeys.KnownPreference(
                PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS,
                "Constructs ignore patterns",
                "Gitignore-style path ignore rules for the Constructs view",
            )
}
