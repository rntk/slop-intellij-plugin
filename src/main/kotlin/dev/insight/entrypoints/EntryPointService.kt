package dev.insight.entrypoints

import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.insight.agent.ProjectFiles
import dev.insight.agent.ToolInputException
import dev.insight.chat.projectTools
import dev.insight.graph.CallGraphResult
import dev.insight.settings.configuredContextChars
import dev.insight.settings.ChatSettings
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
class EntryPointService(private val project: Project, val scope: CoroutineScope) {
    val cache = EntryPointCache()
    val decisionsCache = EntryPointDecisionCache()
    private val files = ProjectFiles(project)
    private val results = mutableMapOf<EntryPointApi, EntryPointResult>()
    private val known = MutableStateFlow<List<EntryPoint>>(emptyList())
    /** Successful results from both APIs; failed or cancelled searches retain previous results. */
    val entryPoints = known.asStateFlow()

    /** [graph] supplies call-graph hints when the application graph is built; the search works without it. */
    suspend fun find(graph: CallGraphResult?, progress: EntryPointProgress = EntryPointProgress.NONE,
        api: EntryPointApi = EntryPointApi.LLM): EntryPointResult {
        val hints = graph?.let { built ->
            withContext(Dispatchers.Default) {
                readAction {
                    EntryPointHints.fromGraph(built.graph, { path ->
                        LocalFileSystem.getInstance().findFileByPath(path)?.takeIf(files.index::isInContent)?.let(files::display)
                    })
                }
            }
        }.orEmpty()
        val tools = projectTools(project).filter {
            it.definition.name in setOf(EntryPointFinder.LIST_TOOL, EntryPointFinder.READ_TOOL, EntryPointFinder.SEARCH_TOOL)
        }
        val result = withContext(Dispatchers.IO) {
            when (api) {
                EntryPointApi.LLM -> EntryPointFinder(configuredLlmClient()::complete, IdeSnapshot(files), tools, cache, maxContextChars = configuredContextChars())
                    .find(hints, progress)
                EntryPointApi.DECISIONS -> DecisionsEntryPointFinder(
                    ChatSettings.getInstance().createDecisionsClient()::evaluate,
                    IdeSnapshot(files),
                    { path -> readAction { files.text(files.resolve(path)) } },
                    cache = decisionsCache,
                    contextWindowTokens = ChatSettings.getInstance().state.decisionsContextWindowTokens,
                ).find(hints, progress)
            }
        }
        currentCoroutineContext().ensureActive()
        synchronized(results) {
            results[api] = result
            known.value = results.values.flatMap { it.entryPoints }.distinct()
        }
        return result
    }

    private class IdeSnapshot(private val files: ProjectFiles) : ProjectSnapshot {
        override suspend fun files(): List<String> = readAction { files.contentFiles(null, null).map(files::display) }

        override suspend fun identify(path: String): FileId? = readAction {
            val file = try { files.resolve(path) } catch (_: ToolInputException) { return@readAction null }
            if (file.isDirectory) return@readAction null
            // Binary or very large files are identified by size and timestamp instead of content.
            val text = files.text(file)
            val content = text ?: "${file.length}:${file.timeStamp}"
            FileId(files.display(file), EntryPointFinder.digest(content), text?.lines()?.size)
        }
    }
}
