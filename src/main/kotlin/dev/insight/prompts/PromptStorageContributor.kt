package dev.insight.prompts

import com.intellij.openapi.components.service
import dev.insight.InsightBundle
import dev.insight.storage.PathStats
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.formatByteSize
import dev.insight.storage.measurePath
import dev.insight.storage.storageDetails
import dev.insight.storage.validateStoragePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The Prompt Constructor's saved draft and library choice, and the prompt library it uses. */
internal class PromptStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject ?: return emptyList()
        val (libraryPath, draft) = context.onEdt {
            project.service<PromptConstructorState>().state.let { it.libraryPath.orEmpty() to it.draft.orEmpty() }
        }
        val library = when {
            libraryPath.isNotBlank() -> customLibraryItem(libraryPath)
            else -> project.basePath?.let { defaultLibraryItem(Path.of(it)) }
        }
        return listOfNotNull(stateItem(libraryPath, draft), library)
    }

    private fun stateItem(libraryPath: String, draft: String): StoredDataItem? {
        if (draft.isEmpty() && libraryPath.isEmpty()) return null
        val bytes = (draft.toByteArray().size + libraryPath.toByteArray().size).toLong()
        return StoredDataItem(
            id = "current:prompt-constructor-state",
            name = InsightBundle.message("storage.prompt.state.name"),
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.SAVED_DATA,
            sizeBytes = bytes,
            itemCount = null,
            lastModifiedMillis = null,
            location = InsightBundle.message("storage.location.workspace", PromptConstructorState.STATE_NAME),
            diskPath = null,
            description = InsightBundle.message("storage.prompt.state.description"),
            details = listOf(
                InsightBundle.message("storage.prompt.state.details.library",
                    libraryPath.ifBlank { InsightBundle.message("storage.prompt.state.details.default") }),
                InsightBundle.message("storage.prompt.state.details.draft", draft.length, formatByteSize(bytes)),
                InsightBundle.message("storage.details.workspace"),
            ).joinToString("\n"),
            delete = StorageDelete { context ->
                val state = context.projectService<PromptConstructorState>()
                context.onEdt { state.clear() }
            },
        )
    }

    /** Only the choice is forgotten: the files at a user-chosen location are never deleted. */
    private fun customLibraryItem(libraryPath: String): StoredDataItem {
        val libraryDir = Path.of(libraryPath)
        return StoredDataItem(
            id = "current:prompt-library",
            name = InsightBundle.message("storage.prompt.library.custom.name"),
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.PREFERENCE,
            sizeBytes = null,
            itemCount = null,
            lastModifiedMillis = null,
            location = libraryDir.toString(),
            diskPath = libraryDir,
            description = InsightBundle.message("storage.prompt.library.custom.description"),
            details = storageDetails(null, libraryDir),
            delete = StorageDelete { context ->
                val state = context.projectService<PromptConstructorState>()
                if (!context.onEdt { state.forgetLibrary(libraryPath) }) {
                    throw IOException(InsightBundle.message("storage.prompt.library.changed"))
                }
            },
        )
    }

    /** The default library's Markdown files; only the files listed now are deleted, so later additions are kept. */
    private fun defaultLibraryItem(projectRoot: Path): StoredDataItem? {
        val libraryDir = PromptConstructorState.defaultLibraryPath(projectRoot.toString())
        if (!Files.isDirectory(libraryDir.parent, NOFOLLOW_LINKS) || !Files.isDirectory(libraryDir, NOFOLLOW_LINKS)) return null
        val library = PromptLibrary(libraryDir)
        val files = PromptKind.entries
            .filter { Files.isDirectory(libraryDir.resolve(it.folder), NOFOLLOW_LINKS) }
            .flatMap(library::files)
            .sorted()
        if (files.isEmpty()) return null
        val measured = files.mapNotNull(::measurePath)
        val stats = PathStats(measured.sumOf { it.bytes }, files.size, measured.mapNotNull { it.lastModifiedMillis }.maxOrNull())
        return StoredDataItem(
            id = "current:prompt-library",
            name = InsightBundle.message("storage.prompt.library.default.name"),
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.USER_FILES,
            sizeBytes = stats.bytes,
            itemCount = files.size,
            lastModifiedMillis = stats.lastModifiedMillis,
            location = libraryDir.toString(),
            diskPath = libraryDir,
            description = InsightBundle.message("storage.prompt.library.default.description"),
            details = storageDetails(stats, libraryDir) + "\n" + files.joinToString("\n") { libraryDir.relativize(it).toString() },
            delete = StorageDelete { context ->
                withContext(Dispatchers.IO) {
                    for (file in files) {
                        val path = validateStoragePath(projectRoot, file)
                        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) Files.deleteIfExists(path)
                    }
                    context.refreshVfs(libraryDir)
                }
            },
        )
    }
}
