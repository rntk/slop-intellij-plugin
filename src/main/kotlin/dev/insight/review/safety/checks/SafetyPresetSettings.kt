package dev.insight.review.safety.checks

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import java.util.UUID

/** The questions in a text field: one per line, trimmed, without blank lines and duplicates. */
fun safetyQuestions(text: String): List<String> =
    text
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/**
 * The user's own safety presets. [presets] lists them after the built-in ones, which are never stored and cannot be
 * changed. Names are unique ignoring case. Invalid changes throw [IllegalArgumentException] with a message for the user;
 * check with [problem] first. Any thread.
 */
@Service(Service.Level.APP)
@State(name = "InsightSafetyPresets", storages = [Storage(SafetyPresetSettings.STORAGE_FILE, roamingType = RoamingType.DISABLED)])
class SafetyPresetSettings : PersistentStateComponent<SafetyPresetSettings.State> {
    // Attributes, because the platform's XML writer and reader trim and re-indent element text but not attributes.
    @Tag("preset")
    class PresetState {
        @get:Attribute("id")
        var id: String = ""

        @get:Attribute("name")
        var name: String = ""

        @get:Attribute("kind")
        var kind: String = ""

        @get:Attribute("text")
        var text: String = ""
    }

    class State {
        @get:XCollection(style = XCollection.Style.v2)
        var presets: MutableList<PresetState> = mutableListOf()
    }

    private var own: List<SafetyPreset> = emptyList()

    @Synchronized
    fun presets(): List<SafetyPreset> = SafetyPresets.BUILT_IN + own

    fun presets(kind: SafetyPresetKind): List<SafetyPreset> = presets().filter { it.kind == kind }

    fun isBuiltIn(id: String): Boolean = SafetyPresets.BUILT_IN.any { it.id == id }

    /** Why a preset cannot have [name] and [text]; null when it can. [id] is the preset being changed. */
    @Synchronized
    fun problem(
        name: String,
        text: String,
        id: String? = null,
    ): String? =
        when {
            name.isBlank() -> "Enter a name"
            text.isBlank() -> "Enter some text"
            presets().any { it.id != id && it.name.equals(name.trim(), ignoreCase = true) } -> "A preset with this name exists"
            else -> null
        }

    @Synchronized
    fun add(
        name: String,
        kind: SafetyPresetKind,
        text: String,
    ): SafetyPreset {
        problem(name, text)?.let { throw IllegalArgumentException(it) }
        val preset = SafetyPreset("user.${UUID.randomUUID()}", clean(name.trim()), kind, clean(text))
        own = own + preset
        return preset
    }

    fun rename(
        id: String,
        name: String,
    ): SafetyPreset = change(id) { it.copy(name = name) }

    fun update(
        id: String,
        text: String,
    ): SafetyPreset = change(id) { it.copy(text = text) }

    @Synchronized
    fun delete(id: String) {
        require(!isBuiltIn(id)) { "Built-in presets cannot be deleted" }
        own = own.filterNot { it.id == id }
    }

    @Synchronized
    private fun change(
        id: String,
        change: (SafetyPreset) -> SafetyPreset,
    ): SafetyPreset {
        require(!isBuiltIn(id)) { "Built-in presets cannot be changed" }
        val old = requireNotNull(own.find { it.id == id }) { "The preset no longer exists" }
        val new = change(old)
        problem(new.name, new.text, id)?.let { throw IllegalArgumentException(it) }
        val cleaned = new.copy(name = clean(new.name.trim()), text = clean(new.text))
        own = own.map { if (it.id == id) cleaned else it }
        return cleaned
    }

    @Synchronized
    override fun getState(): State =
        State().also { state ->
            state.presets =
                own.mapTo(mutableListOf()) { preset ->
                    PresetState().apply {
                        id = preset.id
                        name = preset.name
                        kind = preset.kind.name
                        text = preset.text
                    }
                }
        }

    /** Entries of a kind this version does not know, or without an id, name or text, are dropped. */
    @Synchronized
    override fun loadState(state: State) {
        own =
            state.presets.mapNotNull { stored ->
                val kind = SafetyPresetKind.entries.find { it.name == stored.kind } ?: return@mapNotNull null
                if (stored.id.isEmpty() || stored.name.isBlank() || stored.text.isBlank() || isBuiltIn(stored.id)) {
                    return@mapNotNull null
                }
                SafetyPreset(stored.id, stored.name, kind, stored.text)
            }
    }

    /** Control characters that XML cannot represent would make the whole file unreadable. */
    private fun clean(text: String): String = text.replace(NOT_IN_XML, "")

    companion object {
        const val STORAGE_FILE = "insight-safety-presets.xml"
        private val NOT_IN_XML = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")

        fun getInstance(): SafetyPresetSettings = service()
    }
}
