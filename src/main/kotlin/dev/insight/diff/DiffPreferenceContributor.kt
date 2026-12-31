package dev.insight.diff

import dev.insight.diff.walk.ui.WALKTHROUGH_PREFERENCES_ID
import dev.insight.review.ReviewVocabulary
import dev.insight.settings.PreferenceContributor
import dev.insight.settings.PreferenceKeys

/** The view modes of the Diffs Wall and the Walkthrough, and the Walkthrough's folded steps. */
internal class DiffPreferenceContributor : PreferenceContributor {
    override fun applicationPreferences(): List<PreferenceKeys.KnownPreference> =
        listOf(
            PreferenceKeys.wallModePreference(DIFFS_WALL_LABELS.id, ReviewVocabulary.DIFF.wallName),
            PreferenceKeys.wallModePreference(WALKTHROUGH_PREFERENCES_ID, "Walkthrough"),
            PreferenceKeys.KnownPreference(
                PreferenceKeys.WALKTHROUGH_STEPS_HIDDEN,
                "Walkthrough steps",
                "Whether the Walkthrough's step list is folded away",
            ),
        )
}
