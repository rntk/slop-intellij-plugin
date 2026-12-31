package dev.insight.settings

/**
 * `PropertiesComponent` keys; all plugins share that namespace, so every key carries the plugin id.
 *
 * The Storage page lists the keys that features register through [PreferenceContributor]; register every new key there.
 */
internal object PreferenceKeys {
    const val PREFIX = "dev.insight.workbench."

    fun startPipelines(canvasTitle: String) = "${PREFIX}${canvasTitle.replace(" ", "")}.startPipelines"

    /** The id of the source the Start page last started a review on, and the inputs it had. */
    const val START_SOURCE = "${PREFIX}start.source"
    const val START_DIFF_BASE = "${PREFIX}start.diffBase"
    const val START_DIFF_TARGET = "${PREFIX}start.diffTarget"
    const val START_CODE_PATH = "${PREFIX}start.codePath"

    fun wallMode(wallId: String) = "${PREFIX}wall.$wallId.mode"

    /** Whether the Walkthrough's step list is folded away. */
    const val WALKTHROUGH_STEPS_HIDDEN = "${PREFIX}walkthrough.stepsHidden"

    const val CONSTRUCT_IGNORE_PATTERNS = "${PREFIX}constructs.ignorePatterns"

    /** The focus text of the last safety scan. */
    const val SAFETY_SCAN_FOCUS = "${PREFIX}safety.scanFocus"

    internal data class KnownPreference(
        val key: String,
        val label: String,
        val description: String,
    )

    fun wallModePreference(
        wallId: String,
        wallName: String,
    ) = KnownPreference(wallMode(wallId), "$wallName view mode", "Last selected view mode (Cards or Skim) for $wallName")

    fun allProjectPreferences(): List<KnownPreference> = PreferenceContributor.EP_NAME.extensionList.flatMap { it.projectPreferences() }

    fun allApplicationPreferences(): List<KnownPreference> =
        PreferenceContributor.EP_NAME.extensionList.flatMap { it.applicationPreferences() }
}
