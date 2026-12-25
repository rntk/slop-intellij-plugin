package dev.insight.diff

import dev.insight.review.ReviewVocabulary
import dev.insight.settings.PreferenceContributor
import dev.insight.settings.PreferenceKeys

/** The view mode of the Diffs Wall. */
internal class DiffPreferenceContributor : PreferenceContributor {
    override fun applicationPreferences(): List<PreferenceKeys.KnownPreference> =
        listOf(PreferenceKeys.wallModePreference(DIFFS_WALL_LABELS.id, ReviewVocabulary.DIFF.wallName))
}
