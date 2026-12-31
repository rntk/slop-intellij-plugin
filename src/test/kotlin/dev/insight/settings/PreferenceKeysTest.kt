package dev.insight.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CODE_WALL_LABELS
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.diff.walk.ui.WALKTHROUGH_PREFERENCES_ID
import dev.insight.review.ReviewVocabulary

@Suppress("ktlint:standard:function-naming")
class PreferenceKeysTest : BasePlatformTestCase() {
    private val all get() = PreferenceKeys.allProjectPreferences() + PreferenceKeys.allApplicationPreferences()

    fun `test registered keys are unique and carry the plugin prefix`() {
        val keys = all.map { it.key }
        assertEquals(keys.distinct(), keys)
        assertTrue(keys.all { it.startsWith(PreferenceKeys.PREFIX) })
    }

    fun `test keys built by call sites are registered`() {
        val project = PreferenceKeys.allProjectPreferences().map { it.key }
        listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE).forEach {
            assertTrue(PreferenceKeys.startPipelines(it.canvasTitle) in project)
        }
        assertTrue(PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS in project)
        val application = PreferenceKeys.allApplicationPreferences().map { it.key }
        listOf(DIFFS_WALL_LABELS, CODE_WALL_LABELS).forEach { assertTrue(PreferenceKeys.wallMode(it.id) in application) }
    }

    fun `test features are listed in the order of the storage page`() {
        assertEquals(
            listOf(
                PreferenceKeys.startPipelines(ReviewVocabulary.DIFF.canvasTitle),
                PreferenceKeys.startPipelines(ReviewVocabulary.CODE.canvasTitle),
                PreferenceKeys.START_SOURCE,
                PreferenceKeys.START_DIFF_BASE,
                PreferenceKeys.START_DIFF_TARGET,
                PreferenceKeys.START_CODE_PATH,
                PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS,
                PreferenceKeys.SAFETY_SCAN_FOCUS,
            ),
            PreferenceKeys.allProjectPreferences().map { it.key },
        )
        assertEquals(
            listOf(
                PreferenceKeys.wallMode(DIFFS_WALL_LABELS.id),
                PreferenceKeys.wallMode(WALKTHROUGH_PREFERENCES_ID),
                PreferenceKeys.WALKTHROUGH_STEPS_HIDDEN,
                PreferenceKeys.wallMode(CODE_WALL_LABELS.id),
            ),
            PreferenceKeys.allApplicationPreferences().map { it.key },
        )
    }
}
