package dev.insight.settings

import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptOverride
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptToolOverrides
import dev.insight.prompts.Prompts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class PromptSettingsTest {
    private val part = PromptPart("test.part", "Part", PromptRole.SYSTEM, "project-chat.md")

    /** Through the text of the settings file, as the platform writes and reads it. */
    private fun reload(settings: PromptSettings): PromptSettings {
        val xml = JDOMUtil.write(XmlSerializer.serialize(settings.state))
        return PromptSettings().also { it.loadState(XmlSerializer.deserialize(JDOMUtil.load(xml), PromptSettings.State::class.java)) }
    }

    @Test
    fun `texts survive the settings file exactly`() {
        val texts =
            listOf(
                "\n\n  indented\n\ttabbed  \n\n",
                "windows\r\nand\rold mac",
                " ",
                "\n",
                "<b>&amp; \"quoted\" 'x' ]]> &#10; <!-- --></b>",
                "{{question}} \$1 \\n",
                "nbsp\u00A0, line separator\u2028, 日本語, \uD83D\uDE80",
                "long line\n".repeat(20_000),
            )
        val customization =
            PromptCustomization(
                texts.withIndex().associate { (index, text) -> "part.$index" to PromptOverride(text, "base$index") },
                mapOf(
                    "tools.a" to PromptToolOverrides(setOf("read", "find"), mapOf("open" to PromptOverride(texts[0], "base"))),
                    "tools.b" to PromptToolOverrides(setOf("read")),
                ),
            )
        val settings = PromptSettings().apply { update { customization } }
        val reloaded = reload(settings).customization
        texts.forEachIndexed { index, text -> assertEquals(text, reloaded.parts.getValue("part.$index").text) }
        assertEquals(customization, reloaded)
        assertEquals(PromptCustomization.EMPTY, reload(PromptSettings()).customization)
    }

    @Test
    fun `characters XML cannot hold do not make the file unreadable`() {
        val settings =
            PromptSettings().apply {
                update { it.withText(part, "a\u0001b\u0000c").withText(part.copy(id = "test.other"), "kept") }
            }
        val reloaded = reload(settings).customization
        assertEquals("abc", reloaded.parts.getValue(part.id).text)
        assertEquals("kept", reloaded.parts.getValue("test.other").text)
    }

    @Test
    fun `entries of unknown features survive edits`() {
        val unknown = PromptOverride("Edited", "base")
        val settings =
            reload(
                PromptSettings().apply {
                    update {
                        PromptCustomization(mapOf("gone.part" to unknown), mapOf("gone" to PromptToolOverrides(setOf("tool"))))
                    }
                },
            )
        settings.update { it.withText(part, "Mine") }
        settings.update { it.withoutText(part.id) }
        val kept = reload(settings).customization
        assertEquals(mapOf("gone.part" to unknown), kept.parts)
        assertEquals(setOf("tool"), kept.tools.getValue("gone").disabled)
    }

    @Test
    fun `a snapshot in use is not changed by an edit`() {
        val settings = PromptSettings()
        val turn: Prompts = settings.prompts
        settings.update { it }
        assertSame(turn, settings.prompts)
        settings.update { it.withText(part, "Edited") }
        assertNotSame(turn, settings.prompts)
        assertEquals(part.default, turn.text(part))
        assertEquals("Edited", settings.prompts.text(part))
    }
}
