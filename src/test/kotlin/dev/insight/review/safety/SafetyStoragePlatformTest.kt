package dev.insight.review.safety

import com.intellij.testFramework.LightPlatformTestCase
import dev.insight.core.runWithEvents
import dev.insight.prompts.PromptCatalog
import dev.insight.review.safety.checks.SafetyPresetKind
import dev.insight.review.safety.checks.SafetyPresetSettings
import dev.insight.review.safety.scanner.BUILT_IN_SCANNERS
import dev.insight.review.safety.scanner.ScannerSettings
import dev.insight.storage.IdeStoredDataManager

@Suppress("ktlint:standard:function-naming")
class SafetyStoragePlatformTest : LightPlatformTestCase() {
    fun `test saved presets and scanner settings are listed and deleted`() =
        runWithEvents {
            val presets = SafetyPresetSettings.getInstance()
            val scanners = ScannerSettings.getInstance()
            val manager = IdeStoredDataManager(project)

            suspend fun items() = manager.scan().filter { it.id.startsWith("ide:safety-") }
            assertTrue(items().isEmpty())
            try {
                val preset = presets.add("Mine", SafetyPresetKind.CHECKS, "Is there a key?")
                scanners.update(BUILT_IN_SCANNERS.map { it.copy(enabled = true) })
                val listed = items()
                assertEquals(setOf("ide:safety-preset:${preset.id}", "ide:safety-scanners"), listed.map { it.id }.toSet())
                assertTrue(listed.any { "Is there a key?" in it.details })
                assertEquals(2, manager.deleteItems(listed).deletedCount)
                assertTrue(presets.presets().none { it.id == preset.id })
                assertEquals(BUILT_IN_SCANNERS, scanners.scanners)
                assertTrue(items().isEmpty())
            } finally {
                presets.presets().filterNot { presets.isBuiltIn(it.id) }.forEach { presets.delete(it.id) }
                scanners.update(BUILT_IN_SCANNERS)
            }
        }

    fun `test the prompts of both safety runs can be edited in the settings`() {
        val catalog = PromptCatalog.load()
        assertNotNull(catalog.pipeline("safety.checks"))
        assertNotNull(catalog.pipeline("review.safety-scan"))
    }
}
