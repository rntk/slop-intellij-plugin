package dev.insight.review

import dev.insight.settings.PreferenceContributor
import dev.insight.settings.PreferenceKeys

/** The review Start page's last source and pipeline checkboxes, the Constructs view's ignore rules, and the safety scan's focus. */
internal class ReviewPreferenceContributor : PreferenceContributor {
    override fun projectPreferences(): List<PreferenceKeys.KnownPreference> =
        listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE).map {
            PreferenceKeys.KnownPreference(
                PreferenceKeys.startPipelines(it.canvasTitle),
                "${it.canvasTitle} start pipelines",
                "Remembered pipeline checkboxes on the ${it.canvasTitle} Start page",
            )
        } +
            listOf(
                PreferenceKeys.KnownPreference(
                    PreferenceKeys.START_SOURCE,
                    "Start page source",
                    "The source the Start page last started a review on",
                ),
                PreferenceKeys.KnownPreference(
                    PreferenceKeys.START_DIFF_BASE,
                    "Start page diff base",
                    "The base revision last compared from the Start page",
                ),
                PreferenceKeys.KnownPreference(
                    PreferenceKeys.START_DIFF_TARGET,
                    "Start page diff target",
                    "The target revision last compared from the Start page",
                ),
                PreferenceKeys.KnownPreference(
                    PreferenceKeys.START_CODE_PATH,
                    "Start page folder or file",
                    "The folder or entry file last reviewed from the Start page",
                ),
                PreferenceKeys.KnownPreference(
                    PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS,
                    "Constructs ignore patterns",
                    "Gitignore-style path ignore rules for the Constructs view",
                ),
                PreferenceKeys.KnownPreference(
                    PreferenceKeys.SAFETY_SCAN_FOCUS,
                    "Safety scan focus",
                    "The focus text of the last LLM safety scan",
                ),
            )
}
