package dev.insight.settings

import com.intellij.openapi.extensions.ExtensionPointName

/**
 * The preferences one feature remembers, as the Storage page lists them (extension point
 * `dev.insight.preferenceContributor`). Contributions are listed in registration order.
 */
internal interface PreferenceContributor {
    fun projectPreferences(): List<PreferenceKeys.KnownPreference> = emptyList()

    fun applicationPreferences(): List<PreferenceKeys.KnownPreference> = emptyList()

    companion object {
        val EP_NAME: ExtensionPointName<PreferenceContributor> = ExtensionPointName.create("dev.insight.preferenceContributor")
    }
}
