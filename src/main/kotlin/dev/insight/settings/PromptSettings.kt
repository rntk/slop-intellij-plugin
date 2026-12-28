package dev.insight.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptOverride
import dev.insight.prompts.PromptProblem
import dev.insight.prompts.PromptToolOverrides
import dev.insight.prompts.Prompts
import java.util.concurrent.ConcurrentHashMap

/**
 * The user's prompt edits, kept apart from [ChatSettings] because the texts can be long. Any thread may use it. Entries
 * of unknown parts and pipelines are kept, so edits survive while an optional feature is off.
 */
@Service(Service.Level.APP)
@State(name = "InsightPrompts", storages = [Storage(PromptSettings.STORAGE_FILE, roamingType = RoamingType.DISABLED)])
class PromptSettings : PersistentStateComponent<PromptSettings.State> {
    // Attributes, because the platform's XML writer and reader trim and re-indent element text but not attributes.
    @Tag("text")
    class TextState {
        /** A part id, or a tool name within a [PipelineState]. */
        @get:Attribute("id")
        var id: String = ""

        /** Fingerprint of the default the text was written against. */
        @get:Attribute("base")
        var base: String = ""

        @get:Attribute("value")
        var value: String = ""
    }

    @Tag("pipeline")
    class PipelineState {
        @get:Attribute("id")
        var id: String = ""

        @get:XCollection(style = XCollection.Style.v2, elementName = "tool", valueAttributeName = "name")
        var disabledTools: MutableList<String> = mutableListOf()

        @get:XCollection(style = XCollection.Style.v2)
        var toolDescriptions: MutableList<TextState> = mutableListOf()
    }

    class State {
        @get:XCollection(style = XCollection.Style.v2)
        var parts: MutableList<TextState> = mutableListOf()

        @get:XCollection(style = XCollection.Style.v2)
        var pipelines: MutableList<PipelineState> = mutableListOf()
    }

    private val reported = ConcurrentHashMap.newKeySet<String>()

    /** The current snapshot; replaced as a whole on every change. */
    @Volatile
    var prompts: Prompts = snapshot(PromptCustomization.EMPTY)
        private set

    val customization: PromptCustomization get() = prompts.customization

    /** Replaces the edits with the result of [change], which gets the current ones. New turns and jobs use the result. */
    @Synchronized
    fun update(change: (PromptCustomization) -> PromptCustomization) {
        val changed = change(customization)
        if (changed != customization) prompts = snapshot(changed)
    }

    override fun getState(): State = customization.toState()

    override fun loadState(state: State) = update { state.toCustomization() }

    private fun snapshot(customization: PromptCustomization) =
        Prompts(customization) { id, problems ->
            // Once per edit rather than per use or snapshot; the text itself may be private.
            val problem = "$id: ${problems.joinToString(transform = PromptProblem::message)}"
            if (reported.add(problem)) LOG.warn("Using the default prompt text instead of the customized one. $problem")
        }

    companion object {
        const val STORAGE_FILE = "insight-prompts.xml"
        private val LOG = logger<PromptSettings>()

        fun getInstance(): PromptSettings = service()
    }
}

/** Control characters that XML cannot represent, even escaped: one of them would make the whole file unreadable. */
private val NOT_IN_XML = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")

internal fun PromptCustomization.toState(): PromptSettings.State {
    fun texts(overrides: Map<String, PromptOverride>) =
        overrides.toSortedMap().mapTo(mutableListOf()) { (key, override) ->
            PromptSettings.TextState().apply {
                id = key
                base = override.defaultFingerprint
                value = override.text.replace(NOT_IN_XML, "")
            }
        }
    return PromptSettings.State().also { state ->
        state.parts = texts(parts)
        state.pipelines =
            tools.toSortedMap().mapTo(mutableListOf()) { (pipelineId, overrides) ->
                PromptSettings.PipelineState().apply {
                    id = pipelineId
                    disabledTools = overrides.disabled.sorted().toMutableList()
                    toolDescriptions = texts(overrides.descriptions)
                }
            }
    }
}

internal fun PromptSettings.State.toCustomization(): PromptCustomization {
    fun overrides(texts: List<PromptSettings.TextState>) =
        texts.filter { it.id.isNotEmpty() }.associate { it.id to PromptOverride(it.value, it.base) }
    return PromptCustomization(
        overrides(parts),
        pipelines
            .filter { it.id.isNotEmpty() }
            .associate { it.id to PromptToolOverrides(it.disabledTools.toSet(), overrides(it.toolDescriptions)) },
    )
}

/**
 * The prompts as customized in the settings, as an immutable snapshot. Service and UI code takes one per chat turn or
 * background job and passes it to the workflow, which never calls this itself. Any thread.
 */
internal fun configuredPrompts(): Prompts = PromptSettings.getInstance().prompts
