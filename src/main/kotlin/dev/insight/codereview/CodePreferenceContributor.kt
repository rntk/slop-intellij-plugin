package dev.insight.codereview

import dev.insight.review.ReviewVocabulary
import dev.insight.settings.PreferenceContributor
import dev.insight.settings.PreferenceKeys

/** The view mode of the Code Wall. */
internal class CodePreferenceContributor : PreferenceContributor {
    override fun applicationPreferences(): List<PreferenceKeys.KnownPreference> =
        listOf(PreferenceKeys.wallModePreference(CODE_WALL_LABELS.id, ReviewVocabulary.CODE.wallName))
}
