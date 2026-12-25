package dev.insight.settings

/**
 * `PropertiesComponent` keys; all plugins share that namespace, so every key carries the plugin id.
 *
 * The Storage page lists the keys that features register through [PreferenceContributor]; register every new key there.
 */
internal object PreferenceKeys {
    const val PREFIX = "dev.insight.workbench."

    fun startPipelines(canvasTitle: String) = "${PREFIX}${canvasTitle.replace(" ", "")}.startPipelines"

    fun wallMode(wallId: String) = "${PREFIX}wall.$wallId.mode"

    const val CONSTRUCT_IGNORE_PATTERNS = "${PREFIX}constructs.ignorePatterns"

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
