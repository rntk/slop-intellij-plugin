package dev.insight.prompts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptsTest {
    @Test fun `the tools preview shows enabled tools with the edited descriptions`() {
        val part = PromptPart("sample.system", "System", PromptRole.SYSTEM, "project-chat.md")
        val tools = listOf(PromptTool("read", "Reads."), PromptTool("list", "Lists."))
        val pipeline =
            PromptPipeline("sample", "Sample", "Samples", "", PromptApi.LLM, listOf(part), tools) { PromptPreview(emptyList()) }
        val edits =
            PromptCustomization.EMPTY
                .withToolDescription(pipeline, tools[0], "Reads one file.")
                .withToolEnabled(pipeline, tools[1], false)
        assertEquals("read: Reads.\n\nlist: Lists.", pipeline.toolsPreview(Prompts.BUNDLED)?.text)
        assertEquals("read: Reads one file.", pipeline.toolsPreview(Prompts(edits))?.text)
    }

    private val question = PromptVariable("question", "The question")
    private val user = PromptPart("test.user", "User", PromptRole.USER, "chat-question.md", listOf(question))
    private val shared = PromptPart("test.shared", "Shared", PromptRole.SYSTEM, "project-chat.md")
    private val read = PromptTool("read", "Reads.")
    private val finish = PromptTool("finish", "Finishes.", required = true)

    private fun pipeline(
        id: String,
        vararg parts: PromptPart,
        tools: List<PromptTool> = emptyList(),
    ) = PromptPipeline(id, id, "Tests", "", PromptApi.LLM, parts.toList(), tools) { prompts ->
        PromptPreview(parts.map { PromptBlock(it.title, prompts.text(it)) })
    }

    private val chat = pipeline("test.chat", shared, user, tools = listOf(read, finish))
    private val other = pipeline("test.other", shared)

    private fun edited(
        part: PromptPart,
        text: String,
    ) = Prompts(PromptCustomization.EMPTY.withText(part, text))

    @Test
    fun `bundled prompts render the default and check the values strictly`() {
        assertEquals("Why?", Prompts.BUNDLED.render(user, mapOf("question" to "Why?")))
        assertEquals(PromptTemplates.load("project-chat.md"), Prompts.BUNDLED.text(shared))
        assertThrows(IllegalArgumentException::class.java) { Prompts.BUNDLED.render(user) }
        assertThrows(IllegalArgumentException::class.java) { Prompts.BUNDLED.render(shared, mapOf("question" to "x")) }
    }

    @Test
    fun `edited text renders literally in a single pass`() {
        val evidence = "{{question}} {{other}} \$1 \\n"
        assertEquals("<$evidence|$evidence>", edited(user, "<{{question}}|{{question}}>").render(user, mapOf("question" to evidence)))
    }

    @Test
    fun `an edited text may leave out optional variables only`() {
        val optional = user.copy(variables = listOf(question.copy(required = false)))
        assertEquals("Fixed", edited(optional, "Fixed").render(optional, mapOf("question" to "Why?")))
        assertThrows("The caller still passes every variable", IllegalArgumentException::class.java) {
            edited(optional, "Fixed").render(optional)
        }
    }

    @Test
    fun `validation names each problem`() {
        assertEquals(emptyList<PromptProblem>(), user.validate("Q: {{question}}"))
        assertEquals(
            listOf(PromptProblem.UnknownVariable("typo"), PromptProblem.MissingVariable("question")),
            user.validate("{{typo}} {{ question }}"),
        )
        assertEquals(listOf(PromptProblem.Blank), shared.validate(" \n"))
        assertEquals(emptyList<PromptProblem>(), shared.copy(allowBlank = true).validate(""))
        assertEquals(listOf(PromptProblem.Blank), read.validate(""))
    }

    @Test
    fun `an invalid stored text falls back to the default and is reported`() {
        val customization = PromptCustomization(mapOf(user.id to PromptOverride("{{gone}}", "old")))
        val reported = mutableListOf<Pair<String, List<PromptProblem>>>()
        val prompts = Prompts(customization) { id, problems -> reported += id to problems }
        assertEquals("Why?", prompts.render(user, mapOf("question" to "Why?")))
        val problems = listOf(PromptProblem.UnknownVariable("gone"), PromptProblem.MissingVariable("question"))
        assertEquals(listOf(user.id to problems), reported)
        assertEquals(problems, customization.problems(user))
        assertEquals("", prompts.fingerprint(chat))
    }

    @Test
    fun `a shared part has one override for every pipeline`() {
        val prompts = edited(shared, "Edited")
        for (pipeline in listOf(chat, other)) {
            assertEquals(
                "Edited",
                pipeline
                    .preview(prompts)
                    .blocks
                    .first()
                    .text,
            )
            assertNotEquals("", prompts.fingerprint(pipeline))
        }
        assertEquals("", edited(user, "Q: {{question}}").fingerprint(other))
    }

    @Test
    fun `the fingerprint follows effective changes only`() {
        assertEquals("", Prompts.BUNDLED.fingerprint(chat))
        assertEquals("key", Prompts.BUNDLED.cacheKey(chat, "key"))
        val first = edited(shared, "One")
        assertEquals(first.fingerprint(chat), edited(shared, "One").fingerprint(chat))
        val tools = PromptCustomization.EMPTY.withToolEnabled(chat, read, false)
        val description = PromptCustomization.EMPTY.withToolDescription(chat, read, "Looks.")
        val keys =
            listOf(
                Prompts.BUNDLED,
                first,
                edited(shared, "Two"),
                Prompts(tools),
                Prompts(description),
            ).map { it.cacheKey(chat, "key") }
        assertEquals(keys.size, keys.distinct().size)
        val ineffective =
            PromptCustomization(
                mapOf("gone.part" to PromptOverride("x", ""), shared.id to PromptOverride(shared.default, "old")),
                mapOf(
                    chat.id to PromptToolOverrides(setOf("finish", "gone"), mapOf("read" to PromptOverride(" ", ""))),
                    "gone" to PromptToolOverrides(setOf("read")),
                ),
            )
        assertEquals("", Prompts(ineffective).fingerprint(chat))
    }

    @Test
    fun `required and undeclared tools stay enabled whatever is stored`() {
        val stored = PromptToolOverrides(setOf("read", "finish", "gone"), mapOf("finish" to PromptOverride("Ends.", "")))
        val policy = Prompts(PromptCustomization(tools = mapOf(chat.id to stored))).tools(chat)
        assertEquals(setOf("read"), policy.disabled)
        assertTrue(policy.isEnabled("finish"))
        assertEquals("Ends.", policy.description(finish))
        assertEquals("Reads.", policy.description(read))
        assertThrows(IllegalArgumentException::class.java) { PromptCustomization.EMPTY.withToolEnabled(chat, finish, false) }
    }

    @Test
    fun `saving a default stores nothing`() {
        val customized =
            PromptCustomization.EMPTY
                .withText(shared, "Edited")
                .withToolEnabled(chat, read, false)
                .withToolDescription(chat, read, "Looks.")
        assertFalse(customized.isEmpty)
        val restored =
            customized
                .withText(shared, shared.default)
                .withToolEnabled(chat, read, true)
                .withToolDescription(chat, read, read.description)
        assertEquals(PromptCustomization.EMPTY, restored)
        assertEquals(PromptCustomization.EMPTY, customized.withoutText(shared.id).withoutTools(chat.id))
    }

    @Test
    fun `an override knows that its default changed`() {
        val current = PromptCustomization.EMPTY.withText(shared, "Edited")
        assertFalse(current.defaultChanged(shared))
        val old = PromptCustomization(mapOf(shared.id to PromptOverride.of("Edited", "Former default")))
        assertTrue(old.defaultChanged(shared))
        assertTrue("Saving it unchanged is no acknowledgement", old.withText(shared, "Edited").defaultChanged(shared))
        assertFalse(old.withText(shared, "Edited again").defaultChanged(shared))
        assertFalse(PromptCustomization.EMPTY.defaultChanged(shared))
    }

    @Test
    fun `a snapshot does not see later changes`() {
        val parts = mutableMapOf(shared.id to PromptOverride("One", ""))
        val customization = PromptCustomization(parts)
        val snapshot = Prompts(customization)
        parts[shared.id] = PromptOverride("Two", "")
        customization.withText(shared, "Three")
        assertEquals("One", snapshot.text(shared))
        assertSame(customization, snapshot.customization)
    }
}
