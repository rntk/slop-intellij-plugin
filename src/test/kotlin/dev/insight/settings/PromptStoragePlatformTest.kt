package dev.insight.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.core.runWithEvents
import dev.insight.prompts.PromptCatalog
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptOverride
import dev.insight.prompts.PromptToolOverrides
import dev.insight.storage.IdeStoredDataManager

@Suppress("ktlint:standard:function-naming")
class PromptStoragePlatformTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            PromptSettings.getInstance().update { PromptCustomization.EMPTY }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun `test customized prompts are listed and deleting them restores the defaults`() =
        runWithEvents {
            val pipeline = PromptCatalog.load().pipelines.first { it.tools.any { tool -> !tool.required } }
            val part = pipeline.parts.first()
            val settings = PromptSettings.getInstance()
            settings.update {
                PromptCustomization(
                    mapOf(part.id to PromptOverride("Edited text", ""), "gone.part" to PromptOverride("Old", "")),
                    mapOf(pipeline.id to PromptToolOverrides(setOf(pipeline.tools.first { !it.required }.name))),
                )
            }
            assertEquals("Edited text", configuredPrompts().text(part))
            val manager = IdeStoredDataManager(project)
            val items = manager.scan().filter { it.id.startsWith("ide:prompt") }
            assertEquals(
                setOf("ide:prompt:${part.id}", "ide:prompt:gone.part", "ide:prompt-tools:${pipeline.id}"),
                items.map { it.id }.toSet(),
            )
            assertTrue(items.first { it.id == "ide:prompt:${part.id}" }.details.contains("Edited text"))
            assertEquals(3, manager.deleteItems(items).deletedCount)
            assertTrue(settings.customization.isEmpty)
            assertEquals(part.default, configuredPrompts().text(part))
        }
}
