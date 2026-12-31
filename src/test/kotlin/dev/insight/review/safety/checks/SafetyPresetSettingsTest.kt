package dev.insight.review.safety.checks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyPresetSettingsTest {
    private val settings = SafetyPresetSettings()

    @Test
    fun splitsQuestions() {
        assertEquals(listOf("a?", "b?"), safetyQuestions("  a? \r\n\n b?\na?\n  "))
    }

    @Test
    fun builtInsAreAvailableReadOnlyAndNotStored() {
        val builtIn = SafetyPresets.BUILT_IN
        assertEquals(builtIn.size, builtIn.map { it.id }.toSet().size)
        assertEquals(builtIn.size, builtIn.map { it.name.lowercase() }.toSet().size)
        assertEquals(7, settings.presets(SafetyPresetKind.CHECKS).size)
        assertEquals(4, settings.presets(SafetyPresetKind.LLM_FOCUS).size)
        assertTrue(settings.state.presets.isEmpty())
        val id = builtIn.first().id
        assertThrows(IllegalArgumentException::class.java) { settings.delete(id) }
        assertThrows(IllegalArgumentException::class.java) { settings.rename(id, "x") }
        assertThrows(IllegalArgumentException::class.java) { settings.update(id, "x") }
    }

    @Test
    fun addsChangesDeletesAndRestores() {
        val added = settings.add(" Mine ", SafetyPresetKind.CHECKS, "a?\nb?")
        settings.rename(added.id, "Yours")
        settings.update(added.id, "c?")
        val restored = SafetyPresetSettings().apply { loadState(settings.state) }

        assertEquals(added.copy(name = "Yours", text = "c?"), restored.presets().last())
        restored.delete(added.id)
        assertEquals(SafetyPresets.BUILT_IN, restored.presets())
    }

    @Test
    fun rejectsBlankAndDuplicateNamesAndTexts() {
        val added = settings.add("Mine", SafetyPresetKind.LLM_FOCUS, "text")

        assertNotNull(settings.problem(" ", "t"))
        assertNotNull(settings.problem("n", " "))
        assertNotNull(settings.problem("mine ", "t"))
        assertNotNull(settings.problem("INJECTION", "t"))
        assertNull(settings.problem("mine", "t", added.id))
        assertThrows(IllegalArgumentException::class.java) { settings.add("Mine", SafetyPresetKind.CHECKS, "q?") }
        assertThrows(IllegalArgumentException::class.java) { settings.update(added.id, "") }
    }
}
