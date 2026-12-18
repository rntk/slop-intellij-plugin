package dev.insight.settings

import com.intellij.openapi.application.PathManager
import dev.insight.InsightBundle
import dev.insight.decisions.DecisionBackend
import dev.insight.decisions.GOOGLE_DECISIONS_ENDPOINT
import dev.insight.settings.ChatSettings.Companion.GOOGLE_DECISIONS_CREDENTIAL
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.formatByteSize
import dev.insight.storage.measurePath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Insight Chat and Decisions settings: an overview, each configured model, and leftover legacy provider fields. */
internal class ChatSettingsStorageContributor : StorageContributor {
    private class ModelSnapshot(
        val id: String,
        val label: String,
        val provider: String,
        val model: String,
        val serverUrl: String,
        val credential: String,
    )

    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val settings = ChatSettings.getInstance()

        class Snapshot(
            val models: List<ModelSnapshot>,
            val defaultLabel: String?,
            val decisionsUrl: String,
            val decisionsBackend: DecisionBackend,
            val llmLimit: Int,
            val decisionsLimit: Int,
            val record: Boolean,
            val hasLegacy: Boolean,
        )
        val snapshot =
            context.onEdt {
                val state = settings.state
                Snapshot(
                    state.models.map {
                        ModelSnapshot(
                            it.id.orEmpty(),
                            it.label,
                            it.provider.displayName,
                            it.model.orEmpty(),
                            it.serverUrl.orEmpty(),
                            it.credentialName,
                        )
                    },
                    state.defaultModel?.label,
                    state.decisionsUrl.orEmpty(),
                    state.decisionsBackend,
                    state.maxConcurrentLlmRequests,
                    state.maxConcurrentDecisionRequests,
                    settings.recordApiTraffic,
                    settings.hasLegacyProviderFields,
                )
            }
        val configFile = Path.of(PathManager.getOptionsPath(), ChatSettings.STORAGE_FILE)
        val configStats = measurePath(configFile)
        val diskPath = configFile.takeIf { Files.exists(it) }

        fun saved(value: Boolean) = InsightBundle.message(if (value) "storage.chat.key.saved" else "storage.chat.key.not.set")

        val googleDecisions = snapshot.decisionsBackend.googleModel != null
        val decisionsUrl =
            if (googleDecisions) {
                GOOGLE_DECISIONS_ENDPOINT
            } else {
                snapshot.decisionsUrl.ifBlank {
                    InsightBundle.message(
                        "storage.chat.default",
                    )
                }
            }
        val decisionsKey = if (googleDecisions) settings.apiKey(GOOGLE_DECISIONS_CREDENTIAL) else settings.decisionsApiKey
        val overview =
            StoredDataItem(
                id = "ide:chat-settings",
                name = InsightBundle.message("storage.chat.settings.name"),
                scope = StorageScope.IDE_WIDE,
                kind = StorageKind.SETTINGS,
                sizeBytes = configStats?.bytes,
                itemCount = snapshot.models.size,
                lastModifiedMillis = configStats?.lastModifiedMillis,
                location = configFile.toString(),
                diskPath = diskPath,
                description = InsightBundle.message("storage.chat.settings.description", snapshot.models.size),
                details =
                    InsightBundle.message(
                        "storage.chat.settings.details",
                        configFile,
                        configStats?.let { formatByteSize(it.bytes) } ?: "-",
                        snapshot.models.size,
                        snapshot.defaultLabel ?: InsightBundle.message("storage.chat.none"),
                        decisionsUrl,
                        saved(decisionsKey != null),
                        snapshot.llmLimit,
                        snapshot.decisionsLimit,
                        snapshot.record.toString(),
                        snapshot.decisionsBackend.settingsLabel,
                    ),
                delete = null,
            )
        val legacy =
            if (!snapshot.hasLegacy) {
                null
            } else {
                StoredDataItem(
                    id = "ide:chat-settings-legacy",
                    name = InsightBundle.message("storage.chat.legacy.name"),
                    scope = StorageScope.IDE_WIDE,
                    kind = StorageKind.SETTINGS,
                    sizeBytes = null,
                    itemCount = null,
                    lastModifiedMillis = configStats?.lastModifiedMillis,
                    location = configFile.toString(),
                    diskPath = diskPath,
                    description = InsightBundle.message("storage.chat.legacy.description"),
                    details = InsightBundle.message("storage.chat.legacy.details"),
                    delete = StorageDelete { it.onEdt { ChatSettings.getInstance().clearLegacyProviderFields() } },
                )
            }
        val models =
            snapshot.models.map { model ->
                val hasKey = settings.apiKey(model.credential) != null
                StoredDataItem(
                    id = "ide:model:${model.id}:${model.credential}",
                    name = InsightBundle.message("storage.chat.model.name", model.label),
                    scope = StorageScope.IDE_WIDE,
                    kind = StorageKind.SETTINGS,
                    sizeBytes = null,
                    itemCount = null,
                    lastModifiedMillis = null,
                    location = ChatSettings.STORAGE_FILE + if (hasKey) " + PasswordSafe" else "",
                    diskPath = diskPath,
                    description =
                        model.provider +
                            model.model
                                .takeIf { it.isNotBlank() }
                                ?.let { " · $it" }
                                .orEmpty(),
                    details =
                        InsightBundle.message(
                            "storage.chat.model.details",
                            model.label,
                            model.provider,
                            model.model.ifBlank { InsightBundle.message("storage.chat.server.default") },
                            model.serverUrl.ifBlank { InsightBundle.message("storage.chat.provider.default") },
                            saved(hasKey),
                        ),
                    // A model without an id cannot be addressed, so it is not offered for removal.
                    delete =
                        if (model.id.isBlank()) {
                            null
                        } else {
                            StorageDelete {
                                when (ChatSettings.getInstance().removeModel(model.id)) {
                                    // Already gone, which is what the user asked for.
                                    ChatSettings.ModelRemoval.REMOVED, ChatSettings.ModelRemoval.NOT_FOUND -> Unit
                                    ChatSettings.ModelRemoval.LAST_MODEL -> throw IOException(
                                        InsightBundle.message("storage.chat.model.last"),
                                    )
                                }
                            }
                        },
                )
            }
        return listOfNotNull(overview, legacy) + models
    }
}
