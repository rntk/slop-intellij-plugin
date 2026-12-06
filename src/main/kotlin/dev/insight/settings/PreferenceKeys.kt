package dev.insight.settings

import dev.insight.codereview.CODE_WALL_LABELS
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.review.ReviewVocabulary

/**
 * `PropertiesComponent` keys; all plugins share that namespace, so every key carries the plugin id.
 *
 * Every key a call site can build is registered here, which is what the Storage page lists. Of the builders,
 * [controlsSection] rejects a section that is not
 * registered in [CONTROLS_SECTIONS], so an unregistered key cannot be built.
 */
internal object PreferenceKeys {
    const val PREFIX = "dev.insight.workbench."

    /** One collapsible toolbar section: [controls] names the panel, [id] the section within it. */
    private class ControlsSection(
        val controls: String,
        val id: String,
        val label: String,
        val panel: String,
    )

    private val CONTROLS_SECTIONS =
        listOf(
            ControlsSection("canvas", "controls", "Canvas controls expanded", "Canvas panel controls toolbar"),
            ControlsSection("flows", "controls", "Flows controls expanded", "Flows panel controls toolbar"),
            ControlsSection("graph", "view", "Application Graph View section", "View section in Application Graph"),
            ControlsSection("graph", "filters", "Application Graph Filters section", "Filters section in Application Graph"),
            ControlsSection("graph", "search", "Application Graph Search section", "Search section in Application Graph"),
            ControlsSection("graph", "changes", "Application Graph Changes section", "Changes section in Application Graph"),
            ControlsSection("graph", "legend", "Application Graph Legend section", "Legend section in Application Graph"),
            ControlsSection("chart", "view", "Flow Chart View section", "View section in Flow Chart"),
            ControlsSection("chart", "edit", "Flow Chart Edit section", "Edit section in Flow Chart"),
            ControlsSection("chart", "subflows", "Flow Chart Subflows section", "Subflows section in Flow Chart"),
            ControlsSection("chart", "search", "Flow Chart Search section", "Search section in Flow Chart"),
            ControlsSection("chart", "chat", "Flow Chart Chat section", "Chat section in Flow Chart"),
        )

    /** The key of a collapsible toolbar section; fails fast for one missing from [CONTROLS_SECTIONS]. */
    fun controlsSection(
        controls: String,
        section: String,
    ): String {
        require(CONTROLS_SECTIONS.any { it.controls == controls && it.id == section }) {
            "Register the '$controls' controls section '$section' in PreferenceKeys.CONTROLS_SECTIONS"
        }
        return controlsKey(controls, section)
    }

    private fun controlsKey(
        controls: String,
        section: String,
    ) = "${PREFIX}$controls.controls.$section"

    fun startPipelines(canvasTitle: String) = "${PREFIX}${canvasTitle.replace(" ", "")}.startPipelines"

    fun wallMode(wallId: String) = "${PREFIX}wall.$wallId.mode"

    const val ERROR_HANDLING_IGNORE_PATTERNS = "${PREFIX}errorHandling.ignorePatterns"

    internal data class KnownPreference(
        val key: String,
        val label: String,
        val description: String,
    )

    fun allProjectPreferences(): List<KnownPreference> =
        listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE).map {
            KnownPreference(
                startPipelines(it.canvasTitle),
                "${it.canvasTitle} start pipelines",
                "Remembered pipeline checkboxes on the ${it.canvasTitle} Start page",
            )
        } +
            KnownPreference(
                ERROR_HANDLING_IGNORE_PATTERNS,
                "Constructs ignore patterns",
                "Gitignore-style path ignore rules for the Constructs view",
            ) +
            CONTROLS_SECTIONS.map {
                KnownPreference(controlsKey(it.controls, it.id), it.label, "Whether the ${it.panel} is expanded")
            }

    fun allApplicationPreferences(): List<KnownPreference> =
        listOf(DIFFS_WALL_LABELS to ReviewVocabulary.DIFF, CODE_WALL_LABELS to ReviewVocabulary.CODE).map { (labels, vocabulary) ->
            KnownPreference(
                wallMode(labels.id),
                "${vocabulary.wallName} view mode",
                "Last selected view mode (Cards or Skim) for ${vocabulary.wallName}",
            )
        }
}
