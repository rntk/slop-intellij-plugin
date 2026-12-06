package dev.insight.entrypoints

import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.insight.agent.ProjectFiles
import dev.insight.agent.ToolInputException
import dev.insight.chat.projectTools
import dev.insight.graph.CallGraphResult
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredContextChars
import dev.insight.settings.configuredLlmClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Finds the project's entry points on the current code, reusing earlier work only where the files are unchanged. */
@Service(Service.Level.PROJECT)
class EntryPointService(
    private val project: Project,
    val scope: CoroutineScope,
) {
    val cache = EntryPointCache()
    val decisionsCache = EntryPointDecisionCache()
    private val files = ProjectFiles(project)
    private val results = mutableMapOf<EntryPointApi, EntryPointResult>()
    private val known = MutableStateFlow<List<EntryPoint>>(emptyList())

    /** Successful results from both APIs; failed or cancelled searches retain previous results. */
    val entryPoints = known.asStateFlow()

    /** [graph] supplies call-graph hints when the application graph is built; the search works without it. */
    suspend fun find(
        graph: CallGraphResult?,
        progress: EntryPointProgress = EntryPointProgress.NONE,
        api: EntryPointApi = EntryPointApi.LLM,
    ): EntryPointResult {
        val hints =
            graph
                ?.let { built ->
                    withContext(Dispatchers.Default) {
                        readAction {
                            EntryPointHints.fromGraph(built.graph, { path ->
                                LocalFileSystem
                                    .getInstance()
                                    .findFileByPath(path)
                                    ?.takeIf(files.index::isInContent)
                                    ?.let(files::display)
                            })
                        }
                    }
                }.orEmpty()
        val tools =
            projectTools(project).filter {
                it.definition.name in setOf(EntryPointFinder.LIST_TOOL, EntryPointFinder.READ_TOOL, EntryPointFinder.SEARCH_TOOL)
            }
        val result =
            withContext(Dispatchers.Default) {
                when (api) {
                    EntryPointApi.LLM -> {
                        val client = withContext(Dispatchers.IO) { configuredLlmClient() }
                        EntryPointFinder(client::complete, IdeSnapshot(files), tools, cache, maxContextChars = configuredContextChars())
                            .find(hints, progress)
                    }
                    EntryPointApi.DECISIONS -> {
                        val settings = ChatSettings.getInstance()
                        val client = withContext(Dispatchers.IO) { settings.createDecisionsClient() }
                        DecisionsEntryPointFinder(
                            client::evaluate,
                            IdeSnapshot(files),
                            { path -> files.text(readAction { files.resolve(path) }) },
                            cache = decisionsCache,
                            contextWindowTokens = settings.state.decisionsContextWindowTokens,
                        ).find(hints, progress)
                    }
                }
            }
        currentCoroutineContext().ensureActive()
        synchronized(results) {
            results[api] = result
            known.value = results.values.flatMap { it.entryPoints }.distinct()
        }
        return result
    }

    private class IdeSnapshot(
        private val files: ProjectFiles,
    ) : ProjectSnapshot {
        override suspend fun files(): List<String> = readAction { files.contentFiles(null, null).map(files::display) }

        override suspend fun identify(path: String): FileId? {
            val (file, displayPath) =
                readAction {
                    val file =
                        try {
                            files.resolve(path)
                        } catch (_: ToolInputException) {
                            return@readAction null
                        }
                    if (file.isDirectory) null else file to files.display(file)
                } ?: return null
            // Binary or very large files are identified by size and timestamp instead of content.
            val text = files.text(file)
            val content = text ?: "${file.length}:${file.timeStamp}"
            return FileId(displayPath, EntryPointFinder.digest(content), text?.lineSequence()?.count())
        }
    }
}
