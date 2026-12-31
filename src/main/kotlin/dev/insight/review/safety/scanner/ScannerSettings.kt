package dev.insight.review.safety.scanner

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection

/**
 * The user's scanners. Application level only: these are commands we run, so a checked-out repository must never be able
 * to add or change one. Not roamed, because executables differ between machines. Any thread may use it.
 */
@Service(Service.Level.APP)
@State(name = "InsightScanners", storages = [Storage(ScannerSettings.STORAGE_FILE, roamingType = RoamingType.DISABLED)])
class ScannerSettings : PersistentStateComponent<ScannerSettings.State> {
    // Attributes, because the platform's XML writer and reader trim and re-indent element text but not attributes.
    @Tag("argument")
    class ArgumentState {
        @get:Attribute("value")
        var value: String = ""
    }

    @Tag("scanner")
    class ScannerState {
        @get:Attribute("id")
        var id: String = ""

        @get:Attribute("name")
        var name: String = ""

        @get:Attribute("enabled")
        var enabled: Boolean = false

        /** Set for a built-in the user did not edit: only [enabled] counts, so new defaults of a later version apply. */
        @get:Attribute("builtIn")
        var builtIn: Boolean = false

        @get:Attribute("executable")
        var executable: String = ""

        @get:XCollection(style = XCollection.Style.v2)
        var arguments: MutableList<ArgumentState> = mutableListOf()

        @get:Attribute("output")
        var output: String = ScannerOutput.SARIF.name

        @get:Attribute("workspace")
        var workspace: String = ScannerWorkspace.SNAPSHOT.name

        @get:Attribute("timeoutSeconds")
        var timeoutSeconds: Int = ScannerConfig.DEFAULT_TIMEOUT_SECONDS

        /** Comma separated. */
        @get:Attribute("findingExitCodes")
        var findingExitCodes: String = ""

        @get:Attribute("description")
        var description: String = ""
    }

    class State {
        @get:XCollection(style = XCollection.Style.v2)
        var scanners: MutableList<ScannerState> = mutableListOf()
    }

    /** The user's list, followed by built-ins it does not have yet. Replaced as a whole on every change. */
    @Volatile
    var scanners: List<ScannerConfig> = BUILT_IN_SCANNERS
        private set

    /** A removed built-in comes back, turned off. */
    fun update(changed: List<ScannerConfig>) {
        scanners = withBuiltIns(changed)
    }

    override fun getState(): State = State().also { state -> state.scanners = scanners.mapTo(mutableListOf(), ::toState) }

    override fun loadState(state: State) = update(state.scanners.filter { it.id.isNotBlank() }.map(::restored))

    private fun restored(state: ScannerState): ScannerConfig =
        BUILT_IN_SCANNERS.find { state.builtIn && it.id == state.id }?.copy(enabled = state.enabled) ?: toConfig(state)

    private fun withBuiltIns(list: List<ScannerConfig>): List<ScannerConfig> {
        val own = list.distinctBy { it.id }
        val ids = own.mapTo(HashSet()) { it.id }
        return own + BUILT_IN_SCANNERS.filter { it.id !in ids }
    }

    private fun toState(config: ScannerConfig) =
        ScannerState().apply {
            id = config.id
            builtIn = BUILT_IN_SCANNERS.any { it == config.copy(enabled = it.enabled) }
            name = config.name
            enabled = config.enabled
            executable = config.executable
            arguments = config.arguments.mapTo(mutableListOf()) { argument -> ArgumentState().apply { value = argument } }
            output = config.output.name
            workspace = config.workspace.name
            timeoutSeconds = config.timeoutSeconds
            findingExitCodes = config.findingExitCodes.sorted().joinToString(",")
            description = config.description
        }

    private fun toConfig(state: ScannerState) =
        ScannerConfig(
            id = state.id,
            name = state.name,
            enabled = state.enabled,
            executable = state.executable,
            arguments = state.arguments.map { it.value },
            output = ScannerOutput.entries.find { it.name == state.output } ?: ScannerOutput.SARIF,
            workspace = ScannerWorkspace.entries.find { it.name == state.workspace } ?: ScannerWorkspace.SNAPSHOT,
            timeoutSeconds = state.timeoutSeconds,
            findingExitCodes = state.findingExitCodes.split(',').mapNotNullTo(LinkedHashSet()) { it.trim().toIntOrNull() },
            description = state.description,
        )

    companion object {
        const val STORAGE_FILE = "insight-scanners.xml"

        fun getInstance(): ScannerSettings = service()
    }
}
