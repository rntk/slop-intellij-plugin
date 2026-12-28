package dev.insight.prompts

import com.google.gson.JsonObject
import dev.insight.agent.ChatTool
import dev.insight.agent.SEARCH_TOOLS
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionJson
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/** What one production run sent: the texts by the role they were sent in, and every tool the model was offered. */
internal class SentPrompts {
    val texts = mutableListOf<Pair<LlmRole?, String>>()
    val tools = LinkedHashMap<String, LlmTool>()

    /** Loads everything there is to load, then gives [answer]. Only requests that [counts] accepts are recorded. */
    fun completion(
        counts: (CompletionRequest) -> Boolean = { true },
        answer: (CompletionRequest) -> String,
    ): CompletionFn = replying(counts) { Completion(answer(it)) }

    /** [completion] with an [answer] that may call tools. */
    fun replying(
        counts: (CompletionRequest) -> Boolean = { true },
        answer: (CompletionRequest) -> Completion,
    ): CompletionFn =
        { request ->
            if (counts(request)) {
                synchronized(this) {
                    request.messages.forEach { texts += it.role to it.content }
                    request.tools.forEach { tools[it.name] = it }
                }
            }
            if (request.tools.any { it.name == SEARCH_TOOLS } && request.messages.none { it.role == LlmRole.TOOL }) {
                Completion("", toolCalls = listOf(LlmToolCall("load", SEARCH_TOOLS, JsonObject().apply { addProperty("max_results", 10) })))
            } else {
                answer(request)
            }
        }

    /** Records the encoded request and answers no question. */
    val decisions: DecisionFn = { request ->
        synchronized(this) { texts += null to DecisionJson.encode(request) }
        DecisionResponse("test", emptyMap(), DecisionUsage(1, 1))
    }
}

/** How production code sends the requests of [pipeline], for checking that a user's edits reach them. */
internal class PipelineRun(
    val pipeline: PromptPipeline,
    val run: suspend (Prompts, SentPrompts) -> Unit,
) {
    fun send(prompts: Prompts): SentPrompts = SentPrompts().also { sent -> runBlockingWithTimeout { run(prompts, sent) } }
}

/** A tool with only a [definition], for requests whose tools are never needed. */
internal fun declaredTool(definition: LlmTool): ChatTool =
    object : ChatTool {
        override val definition = definition

        override suspend fun call(arguments: JsonObject) = "result"
    }

/** Prompts in which the text of [part] is [marker] and its required placeholders. */
internal fun editedPrompts(
    part: PromptPart,
    marker: String,
): Prompts {
    val text = marker + part.variables.filter { it.required }.joinToString("") { " {{${it.name}}}" }
    return Prompts(PromptCustomization.EMPTY.withText(part, text)) { id, problems -> fail("$id: $problems") }
}

/** Every part of the pipeline reaches a request in its role, and is read anew for each run. */
internal fun assertEditedTextsAreSent(runs: List<PipelineRun>) {
    for (case in runs) {
        val defaults = case.send(Prompts.BUNDLED).texts.map { it.second }
        for (part in case.pipeline.parts) {
            val sent = case.send(editedPrompts(part, "FIRST-${part.id}"))
            val role =
                when (part.role) {
                    PromptRole.SYSTEM -> LlmRole.SYSTEM
                    PromptRole.USER -> LlmRole.USER
                    else -> null
                }
            assertTrue(
                "${case.pipeline.id} does not send ${part.id}",
                sent.texts.any { (sentRole, text) -> sentRole == role && "FIRST-${part.id}" in text },
            )
            val other = case.send(editedPrompts(part, "SECOND-${part.id}"))
            assertTrue("${case.pipeline.id} froze ${part.id}", other.texts.none { "FIRST-${part.id}" in it.second })
            assertNotEquals("${case.pipeline.id} ignores ${part.id}", defaults, sent.texts.map { it.second })
        }
    }
}

/** The pipeline declares the tools that are offered; disabling or rewording one changes what the model is offered. */
internal fun assertToolChoicesAreSent(runs: List<PipelineRun>) {
    for (case in runs) {
        val pipeline = case.pipeline
        val offered =
            case
                .send(Prompts.BUNDLED)
                .tools.values
                .filter { it.name != SEARCH_TOOLS }
        assertEquals(pipeline.id, pipeline.tools.map { it.name to it.description }, offered.map { it.name to it.description })
        for (tool in pipeline.tools) {
            val described = case.send(Prompts(PromptCustomization.EMPTY.withToolDescription(pipeline, tool, "EDITED")))
            assertEquals("${pipeline.id}/${tool.name}", "EDITED", described.tools.getValue(tool.name).description)
            if (tool.required) continue
            val disabled = case.send(Prompts(PromptCustomization.EMPTY.withToolEnabled(pipeline, tool, false)))
            assertEquals(
                "${pipeline.id}/${tool.name}",
                pipeline.tools.map(PromptTool::name) - tool.name,
                disabled.tools.keys.filter { it != SEARCH_TOOLS },
            )
        }
    }
}
