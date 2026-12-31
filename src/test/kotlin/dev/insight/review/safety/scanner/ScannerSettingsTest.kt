package dev.insight.review.safety.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannerSettingsTest {
    @Test
    fun keepsTheUsersListAndAddsNewBuiltIns() {
        val settings = ScannerSettings()
        val edited = BUILT_IN_SCANNERS.first().copy(enabled = true, arguments = listOf(" a ", "{dir}"))
        val own = ScannerConfig("mine", "Mine", executable = "mine", output = ScannerOutput.LINES, findingExitCodes = setOf(1, 2))
        settings.update(listOf(own, edited))
        val loaded = ScannerSettings().apply { loadState(settings.state) }
        assertEquals(listOf(own, edited) + BUILT_IN_SCANNERS.drop(1), loaded.scanners)
    }

    @Test
    fun uneditedBuiltInsFollowTheDefaultsOfThisVersion() {
        val stored = ScannerSettings().apply { update(BUILT_IN_SCANNERS.map { it.copy(enabled = true) }) }.state
        stored.scanners.first().executable = "old-name"
        val loaded = ScannerSettings().apply { loadState(stored) }
        assertEquals(BUILT_IN_SCANNERS.map { it.copy(enabled = true) }, loaded.scanners)
    }

    @Test
    fun builtInsAreOff() {
        assertTrue(BUILT_IN_SCANNERS.none { it.enabled })
    }
}
