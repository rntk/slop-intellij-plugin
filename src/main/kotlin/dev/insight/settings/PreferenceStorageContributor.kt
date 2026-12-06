package dev.insight.settings

import com.intellij.ide.util.PropertiesComponent
import dev.insight.InsightBundle
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem

/** Remembered UI choices in project and application [PropertiesComponent]s, as listed by [PreferenceKeys]. */
internal class PreferenceStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject
        val (projectValues, appValues) =
            context.onEdt {
                val projectProps = project?.let { PropertiesComponent.getInstance(it) }
                val projectValues = projectProps?.let { setValues(it, PreferenceKeys.allProjectPreferences()) }.orEmpty()
                projectValues to setValues(PropertiesComponent.getInstance(), PreferenceKeys.allApplicationPreferences())
            }
        return projectValues.map { (pref, value) ->
            item(
                pref,
                value,
                StorageScope.CURRENT_PROJECT,
                "current:pref:",
                "storage.preference.project.name",
                "storage.location.workspace",
            ) {
                PropertiesComponent.getInstance(it.requireProject())
            }
        } +
            appValues.map { (pref, value) ->
                item(pref, value, StorageScope.IDE_WIDE, "ide:pref:", "storage.preference.app.name", "storage.location.ide.preferences") {
                    PropertiesComponent.getInstance()
                }
            }
    }

    private fun setValues(
        props: PropertiesComponent,
        prefs: List<PreferenceKeys.KnownPreference>,
    ) = prefs.mapNotNull { pref -> if (props.isValueSet(pref.key)) pref to props.getValue(pref.key).orEmpty() else null }

    private fun item(
        pref: PreferenceKeys.KnownPreference,
        value: String,
        scope: StorageScope,
        idPrefix: String,
        nameKey: String,
        locationKey: String,
        properties: (StorageContext) -> PropertiesComponent,
    ) = StoredDataItem(
        id = idPrefix + pref.key,
        name = InsightBundle.message(nameKey, pref.label),
        scope = scope,
        kind = StorageKind.PREFERENCE,
        sizeBytes = value.toByteArray().size.toLong(),
        itemCount = null,
        lastModifiedMillis = null,
        location = InsightBundle.message(locationKey, pref.key),
        diskPath = null,
        description = pref.description,
        details =
            InsightBundle.message(
                "storage.preference.details",
                pref.key,
                value.ifBlank { InsightBundle.message("storage.preference.empty") },
                pref.description,
            ),
        delete =
            StorageDelete { context ->
                val props = properties(context)
                context.onEdt { props.unsetValue(pref.key) }
            },
    )
}
