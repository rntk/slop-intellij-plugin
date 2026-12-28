package dev.insight.settings

import com.intellij.openapi.application.PathManager
import dev.insight.InsightBundle
import dev.insight.prompts.PromptCatalog
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptToolOverrides
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.measurePath
import java.nio.file.Path

/** Customized prompt texts and tool lists; deleting one restores its default. Edits of unknown features are listed by id. */
internal class PromptStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val customization = PromptSettings.getInstance().customization
        if (customization.isEmpty) return emptyList()
        val catalog = PromptCatalog.load()
        val file = Path.of(PathManager.getOptionsPath(), PromptSettings.STORAGE_FILE)
        val modified = measurePath(file)?.lastModifiedMillis

        fun item(
            id: String,
            name: String,
            text: String,
            count: Int?,
            users: List<PromptPipeline>,
            delete: () -> Unit,
        ) = StoredDataItem(
            id = id,
            name = name,
            scope = StorageScope.IDE_WIDE,
            kind = StorageKind.SETTINGS,
            sizeBytes = text.toByteArray().size.toLong(),
            itemCount = count,
            lastModifiedMillis = modified,
            location = file.toString(),
            diskPath = file.takeIf { modified != null },
            description =
                if (users.isEmpty()) {
                    InsightBundle.message("storage.prompts.unused")
                } else {
                    InsightBundle.message("storage.prompts.used.by", users.joinToString { it.title })
                },
            details = InsightBundle.message("storage.prompts.details", id.substringAfterLast(':'), file, text),
            delete = StorageDelete { delete() },
        )
        val parts =
            customization.parts.map { (id, override) ->
                item(
                    "ide:prompt:$id",
                    InsightBundle.message("storage.prompts.text.name", partLabel(catalog, id)),
                    override.text,
                    null,
                    catalog.pipelinesUsing(id),
                ) { PromptSettings.getInstance().update { it.withoutText(id) } }
            }
        val tools =
            customization.tools.map { (id, overrides) ->
                val pipeline = catalog.pipeline(id)
                item(
                    "ide:prompt-tools:$id",
                    InsightBundle.message("storage.prompts.tools.name", pipeline?.title ?: id),
                    describe(overrides),
                    (overrides.disabled + overrides.descriptions.keys).size,
                    listOfNotNull(pipeline),
                ) { PromptSettings.getInstance().update { it.withoutTools(id) } }
            }
        return parts + tools
    }

    /** Names the pipeline too, since many parts have the same title; a shared part goes by its own. */
    private fun partLabel(
        catalog: PromptCatalog,
        id: String,
    ): String {
        val title = catalog.part(id)?.title ?: return id
        val pipeline = catalog.pipelinesUsing(id).singleOrNull() ?: return title
        return "${pipeline.title} · $title"
    }

    private fun describe(overrides: PromptToolOverrides): String =
        (
            overrides.disabled.map { InsightBundle.message("storage.prompts.tool.disabled", it) } +
                overrides.descriptions.map { (tool, override) -> "$tool: ${override.text}" }
        ).joinToString("\n")
}
