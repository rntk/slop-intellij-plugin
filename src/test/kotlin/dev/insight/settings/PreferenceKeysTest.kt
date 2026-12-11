package dev.insight.settings

import dev.insight.codereview.CODE_WALL_LABELS
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.review.ReviewVocabulary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferenceKeysTest {
    private val all get() = PreferenceKeys.allProjectPreferences() + PreferenceKeys.allApplicationPreferences()

    @Test
    fun registeredKeysAreUniqueAndCarryThePluginPrefix() {
        val keys = all.map { it.key }
        assertEquals(keys.distinct(), keys)
        assertTrue(keys.all { it.startsWith(PreferenceKeys.PREFIX) })
    }

    @Test
    fun keysBuiltByCallSitesAreRegistered() {
        val project = PreferenceKeys.allProjectPreferences().map { it.key }
        listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE).forEach {
            assertTrue(PreferenceKeys.startPipelines(it.canvasTitle) in project)
        }
        assertTrue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS in project)
        val application = PreferenceKeys.allApplicationPreferences().map { it.key }
        listOf(DIFFS_WALL_LABELS, CODE_WALL_LABELS).forEach { assertTrue(PreferenceKeys.wallMode(it.id) in application) }
    }

    @Test
    fun registeredControlsSectionsBuildTheirRegisteredKey() {
        assertTrue(PreferenceKeys.controlsSection("graph", "search") in all.map { it.key })
        assertTrue(PreferenceKeys.controlsSection("graph", "legend") in all.map { it.key })
    }

    @Test
    fun anUnregisteredControlsSectionCannotBeBuilt() {
        assertThrows(IllegalArgumentException::class.java) { PreferenceKeys.controlsSection("graph", "unregistered") }
        assertFalse(all.any { it.key.endsWith("graph.controls.unregistered") })
    }
}
