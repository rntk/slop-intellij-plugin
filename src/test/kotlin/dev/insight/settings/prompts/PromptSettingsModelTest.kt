package dev.insight.settings.prompts

import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptCatalog
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptOverride
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptPreview
import dev.insight.prompts.PromptProblem
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptTool
import dev.insight.prompts.PromptToolOverrides
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Two pipelines that share a part, for tests that must not depend on the registered ones. */
internal object SamplePrompts {
    val SHARED = PromptPart("sample.shared", "Role", PromptRole.SYSTEM, "visual-code-assistant.md", description = "Opens the prompt.")
    val QUESTION =
        PromptPart(
            "sample.question",
            "Question",
            PromptRole.USER,
            "chat-question.md",
            listOf(PromptVariable("question", "What the reader typed.")),
        )
    val READ = PromptTool("read_file", "Reads a file.")
    val ANSWER = PromptTool("answer", "Gives the answer.", required = true)
    val CHAT = pipeline("sample.chat", "Sample chat", listOf(SHARED, QUESTION), listOf(READ, ANSWER))
    val OTHER = pipeline("sample.other", "Other chat", listOf(SHARED))
    val CATALOG = catalog(CHAT, OTHER)

    fun pipeline(
        id: String,
        title: String,
        parts: List<PromptPart>,
        tools: List<PromptTool> = emptyList(),
        preview: (Prompts) -> PromptPreview = { prompts -> PromptPreview(parts.map { PromptBlock(it.title, prompts.text(it)) }) },
    ) = PromptPipeline(id, title, "Samples", "Answers questions.", PromptApi.LLM, parts, tools, preview)

    fun catalog(vararg pipelines: PromptPipeline) =
        PromptCatalog.of(
            listOf(
                object : PromptContributor {
                    override fun pipelines() = pipelines.toList()
                },
            ),
        )
}

class PromptSettingsModelTest {
    private val shared = PartField(SamplePrompts.SHARED)
    private val question = PartField(SamplePrompts.QUESTION)
    private val read = ToolField(SamplePrompts.CHAT, SamplePrompts.READ)
    private val answer = ToolField(SamplePrompts.CHAT, SamplePrompts.ANSWER)

    private fun model(stored: PromptCustomization = PromptCustomization.EMPTY) = PromptSettingsModel(SamplePrompts.CATALOG, stored)

    @Test
    fun editingAndRevertingIsNotAModification() {
        val model = model()
        for (field in listOf(shared, read)) {
            model.setText(field, "Edited")
            assertTrue(model.isModified && model.isCustomized(field) && model.isCustomized(SamplePrompts.CHAT))
            model.setText(field, field.default)
            assertFalse(model.isModified || model.isAnyCustomized)
        }
        model.setEnabled(read, false)
        assertTrue(model.isModified && model.isCustomized(read) && !model.isTextCustomized(read))
        model.setEnabled(read, true)
        assertFalse(model.isModified)
    }

    @Test
    fun returningToAStoredTextKeepsWhatItWasBasedOn() {
        val model = model(PromptCustomization(mapOf("sample.shared" to PromptOverride("Mine\r\nline", "old default"))))
        assertEquals("Mine\nline", model.text(shared))
        assertTrue(model.defaultChanged(shared) && model.defaultChanged(SamplePrompts.OTHER))
        model.setText(shared, "Mine\nline 2")
        assertTrue("Typing does not settle the changed default", model.defaultChanged(shared))
        model.setText(shared, "Mine\nline")
        assertFalse(model.isModified)
        assertTrue(model.defaultChanged(shared))

        model.acceptDefault(shared)
        assertTrue(model.isModified)
        assertFalse(model.defaultChanged(shared))
        val saved = model.mergeInto(PromptCustomization.EMPTY)
        assertFalse(saved.defaultChanged(SamplePrompts.SHARED))
        model.load(saved)
        assertFalse(model.isModified || model.defaultChanged(shared))
    }

    @Test
    fun aSharedPartHasOneDraft() {
        val model = model()
        model.setText(shared, "Edited")
        assertTrue(model.isCustomized(SamplePrompts.OTHER))
        assertEquals(listOf(SamplePrompts.OTHER), model.otherUsers(SamplePrompts.SHARED, SamplePrompts.CHAT))
        assertEquals(listOf(SamplePrompts.SHARED), model.sharedCustomizedParts(SamplePrompts.CHAT))
        assertEquals(emptyList<PromptPart>(), model().sharedCustomizedParts(SamplePrompts.CHAT))
        model.reset(SamplePrompts.CHAT)
        assertFalse(model.isCustomized(SamplePrompts.OTHER))
    }

    @Test
    fun onlyInvalidEditsBlockSaving() {
        val model = model(PromptCustomization(mapOf("sample.question" to PromptOverride("No placeholder", ""))))
        assertTrue(model.hasProblems(SamplePrompts.CHAT) && model.isStoredText(question))
        assertNull(model.firstInvalidEdit())
        model.setText(shared, "Edited")
        assertNull(model.firstInvalidEdit())

        model.setText(question, "{{question}} {{other}}")
        assertEquals(
            InvalidPromptEdit(SamplePrompts.CHAT, question, listOf(PromptProblem.UnknownVariable("other"))),
            model.firstInvalidEdit(),
        )
        model.setText(question, "Q: {{question}}")
        assertFalse(model.hasProblems(SamplePrompts.CHAT))
        model.setText(read, " ")
        assertEquals(read, model.firstInvalidEdit()?.field)
        assertEquals("Reads a file.", Prompts(model.draft).tools(SamplePrompts.CHAT).description(SamplePrompts.READ))
        model.reset(read)
        assertNull(model.firstInvalidEdit())
    }

    @Test
    fun aRequiredToolStaysOn() {
        val model = model(PromptCustomization(tools = mapOf("sample.chat" to PromptToolOverrides(setOf("answer")))))
        assertTrue(model.isEnabled(answer))
        assertFalse(model.isCustomized(SamplePrompts.CHAT))
        try {
            model.setEnabled(answer, false)
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("A required tool was disabled")
    }

    @Test
    fun resetsApplyToTheDraftOnly() {
        val stored =
            PromptCustomization(
                mapOf("sample.shared" to PromptOverride("Mine", ""), "gone.part" to PromptOverride("Kept", "")),
                mapOf(
                    "sample.chat" to PromptToolOverrides(setOf("read_file", "gone_tool"), mapOf("read_file" to PromptOverride("Read", ""))),
                    "gone" to PromptToolOverrides(setOf("tool")),
                ),
            )
        val model = model(stored)
        model.reset(read)
        assertFalse(model.isCustomized(read))
        assertEquals(setOf("gone_tool"), model.draft.tools["sample.chat"]?.disabled)
        model.resetAll()
        assertFalse(model.isAnyCustomized)
        assertEquals(setOf("gone.part"), model.draft.parts.keys)
        assertEquals(setOf("gone"), model.draft.tools.keys)
        assertEquals(model.draft, model.mergeInto(stored))
        model.load(stored)
        assertEquals(stored, model.draft)
        assertFalse(model.isModified)
    }

    @Test
    fun mergingTouchesOnlyWhatWasChangedHere() {
        val stored =
            PromptCustomization(
                mapOf(
                    "sample.shared" to PromptOverride("Mine", ""),
                    "sample.question" to PromptOverride("{{question}}?", ""),
                ),
                mapOf("sample.chat" to PromptToolOverrides(setOf("read_file"), mapOf("answer" to PromptOverride("Answer", "")))),
            )
        val current =
            PromptCustomization(
                mapOf("added.meanwhile" to PromptOverride("New", "")),
                mapOf("sample.chat" to PromptToolOverrides(setOf("read_file", "added_tool"))),
            )
        assertEquals(current, model(stored).mergeInto(current))

        val model = model(stored)
        model.setText(shared, "Mine 2")
        model.setEnabled(read, true)
        model.setText(read, "Read it")
        val merged = model.mergeInto(current)
        // The question was deleted elsewhere and not changed here, so it stays deleted.
        assertEquals(setOf("sample.shared", "added.meanwhile"), merged.parts.keys)
        assertEquals("Mine 2", merged.parts["sample.shared"]?.text)
        assertEquals(setOf("added_tool"), merged.tools["sample.chat"]?.disabled)
        assertEquals(mapOf("read_file" to "Read it"), merged.tools["sample.chat"]?.descriptions?.mapValues { it.value.text })
    }

    @Test
    fun searchMatchesEveryWordInAnyName() {
        assertTrue(listOf("", " ", "chat", "SAMPLE read_file", "question", "llm").all(SamplePrompts.CHAT::matches))
        assertFalse(listOf("read_file", "question missing").any(SamplePrompts.OTHER::matches))
    }
}
