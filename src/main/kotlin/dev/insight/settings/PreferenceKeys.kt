package dev.insight.settings

/** `PropertiesComponent` keys; all plugins share that namespace, so every key carries the plugin id. */
internal object PreferenceKeys {
    const val PREFIX = "dev.insight.workbench."

    fun controlsSection(controls: String, section: String) = "${PREFIX}$controls.controls.$section"

    fun startPipelines(canvasTitle: String) = "${PREFIX}${canvasTitle.replace(" ", "")}.startPipelines"

    fun wallMode(wallId: String) = "${PREFIX}wall.$wallId.mode"

    const val ERROR_HANDLING_IGNORE_PATTERNS = "${PREFIX}errorHandling.ignorePatterns"
}
