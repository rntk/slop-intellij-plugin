package dev.insight.knowledge

import com.intellij.openapi.components.service
import dev.insight.InsightBundle
import dev.insight.storage.InsightPaths
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.deletePathTree
import dev.insight.storage.measurePath
import dev.insight.storage.pathItem
import dev.insight.storage.validateStoragePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path

/** The project's knowledge base under `.insight/knowledge`. */
internal class KnowledgeStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject ?: return emptyList()
        val directory = project.service<KnowledgeService>().directory() ?: return emptyList()
        val stats = measurePath(directory) ?: return emptyList()
        // Only a directory inside the project is deleted; a custom location elsewhere is shown read-only.
        val deletable =
            project.basePath?.let { directory.toAbsolutePath().normalize().startsWith(Path.of(it).toAbsolutePath().normalize()) } == true
        return listOf(
            pathItem(
                id = "current:knowledge-base",
                name = InsightBundle.message("storage.knowledge.name"),
                scope = StorageScope.CURRENT_PROJECT,
                kind = StorageKind.SAVED_DATA,
                path = directory,
                stats = stats,
                description = InsightBundle.message("storage.knowledge.description"),
                delete =
                    if (!deletable) {
                        null
                    } else {
                        StorageDelete { context ->
                            val owner = context.requireProject()
                            val projectRoot =
                                Path.of(
                                    owner.basePath ?: throw IOException(InsightBundle.message("storage.error.project.unavailable")),
                                )
                            withContext(Dispatchers.IO) {
                                owner.service<KnowledgeService>().resetLoaded { dir ->
                                    val path = validateStoragePath(projectRoot, dir)
                                    deletePathTree(path, pruneEmptyParentDir = path.parent.takeIf(InsightPaths::isProjectLocalDir))
                                    context.refreshVfs(dir)
                                }
                            }
                        }
                    },
            ),
        )
    }
}
