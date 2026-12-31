package dev.insight.review.safety

import com.intellij.openapi.application.PathManager
import dev.insight.review.safety.checks.SafetyPreset
import dev.insight.review.safety.checks.SafetyPresetKind
import dev.insight.review.safety.checks.SafetyPresetSettings
import dev.insight.review.safety.scanner.BUILT_IN_SCANNERS
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerSettings
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.measurePath
import java.nio.file.Path

/** The user's safety presets, one by one, and the scanner settings once they differ from the built-in ones. */
internal class SafetyStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val presets = SafetyPresetSettings.getInstance()
        return presets.presets().filterNot { presets.isBuiltIn(it.id) }.map(::presetItem) +
            listOfNotNull(scannersItem(ScannerSettings.getInstance().scanners))
    }

    private fun presetItem(preset: SafetyPreset): StoredDataItem {
        val kind = if (preset.kind == SafetyPresetKind.CHECKS) "Questions for safety checks" else "Focus of the LLM safety scan"
        return item(
            id = "ide:safety-preset:${preset.id}",
            name = "Safety preset: ${preset.name}",
            file = SafetyPresetSettings.STORAGE_FILE,
            text = preset.text,
            count = null,
            description = kind,
        ) { SafetyPresetSettings.getInstance().delete(preset.id) }
    }

    private fun scannersItem(scanners: List<ScannerConfig>): StoredDataItem? {
        val changed = scanners.filter { it !in BUILT_IN_SCANNERS }
        if (changed.isEmpty()) return null
        return item(
            id = "ide:safety-scanners",
            name = "Safety scanner settings",
            file = ScannerSettings.STORAGE_FILE,
            text = changed.joinToString("\n") { "${it.name}: ${if (it.enabled) "on" else "off"}, ${it.executable}" },
            count = changed.size,
            description = "Scanners you added, changed or turned on. Clearing brings back the built-in ones, turned off.",
        ) { ScannerSettings.getInstance().update(BUILT_IN_SCANNERS) }
    }

    private fun item(
        id: String,
        name: String,
        file: String,
        text: String,
        count: Int?,
        description: String,
        delete: () -> Unit,
    ): StoredDataItem {
        val path = Path.of(PathManager.getOptionsPath(), file)
        val modified = measurePath(path)?.lastModifiedMillis
        return StoredDataItem(
            id = id,
            name = name,
            scope = StorageScope.IDE_WIDE,
            kind = StorageKind.SETTINGS,
            sizeBytes = text.toByteArray().size.toLong(),
            itemCount = count,
            lastModifiedMillis = modified,
            location = path.toString(),
            diskPath = path.takeIf { modified != null },
            description = description,
            details = "$description\nStored in: $path\n\n$text",
            delete = StorageDelete { delete() },
        )
    }
}
