package dev.insight.agent

import com.google.gson.JsonObject
import com.intellij.find.TextSearchService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import dev.insight.core.ProjectFileIgnore
import dev.insight.core.openInTextEditor
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.util.regex.PatternSyntaxException

/** Current project content for extra context, independent of a review's snapshot or selected scope. */
internal fun projectContextTools(project: Project): List<ChatTool> {
    val files = ProjectFiles(project)
    return projectFileTools(files) + SearchTextTool(files)
}

internal fun projectFileTools(project: Project): List<ChatTool> = projectFileTools(ProjectFiles(project))

private fun projectFileTools(files: ProjectFiles): List<ChatTool> = listOf(ListFilesTool(files), ReadFileTool(files))

internal fun openFileTool(files: ProjectFiles): ChatTool = OpenFileTool(files)

internal val projectContextPrompt =
    """
    The review scope is a starting focus, not a boundary. read_file reads eligible project content files; list_files and
    search_text locate them. Paths are relative to the project, not the review scope. These tools return current project
    content, including unsaved edits, which may differ from the snapshot; point_to_code shows snapshot source for included
    files and current content for other project files. Keep current project context apart from snapshot evidence, and
    verify claims about the review with snapshot tools.
    """.trimIndent()

internal class ProjectFiles(
    val project: Project,
    filterModelContext: Boolean = true,
) {
    val index: ProjectFileIndex get() = ProjectFileIndex.getInstance(project)
    private val ignore = if (filterModelContext) ProjectFileIgnore(project) else null

    private fun roots(): List<VirtualFile> =
        (listOfNotNull(project.guessProjectDir()) + ProjectRootManager.getInstance(project).contentRoots).distinct()

    /**
     * Path relative to the project directory, or the absolute path under content roots outside it, so external roots
     * with the same layout never share a display path. [resolve] accepts both forms.
     */
    fun display(file: VirtualFile): String =
        project.guessProjectDir()?.let { VfsUtilCore.getRelativePath(file, it)?.ifEmpty { "." } } ?: file.path

    /** Resolves a model-supplied path to a project content file or directory. */
    fun resolve(path: String): VirtualFile {
        val trimmed = path.trim().replace('\\', '/')
        if ("/../" in "/$trimmed/") throw ToolInputException("Path must not contain '..': $path")
        val roots = roots()
        // An absolute path inside a root names its file directly, under the innermost root containing it.
        val root = roots.filter { trimmed == it.path || trimmed.startsWith(it.path.trimEnd('/') + "/") }.maxByOrNull { it.path.length }
        val file =
            if (root != null) {
                trimmed.removePrefix(root.path).trim('/').let { if (it.isEmpty()) root else root.findFileByRelativePath(it) }
            } else {
                relative(trimmed.trim('/').removePrefix("./").ifEmpty { "." }, roots, path)
            }
        if (file == null || !index.isInContent(file)) throw ToolInputException("No project file or directory at '$path'.")
        exclusion(file)?.let { throw ToolInputException(it) }
        return file
    }

    /** A relative path found under one root, or under several where exactly one displays as [path]. */
    private fun relative(
        path: String,
        roots: List<VirtualFile>,
        input: String,
    ): VirtualFile? {
        val inContent =
            roots
                .mapNotNull { if (path == ".") it else it.findFileByRelativePath(path) }
                .distinct()
                .filter { index.isInContent(it) }
        if (inContent.size <= 1) return inContent.firstOrNull()
        // Keep an excluded match only when needed for the error in resolve.
        val found = inContent.filter { exclusion(it) == null }.ifEmpty { return inContent.firstOrNull() }
        if (found.size <= 1) return found.first()
        return found.singleOrNull { display(it) == path }
            ?: throw ToolInputException("'$input' is in several content roots; use one of: ${found.joinToString(", ") { display(it) }}")
    }

    /** Content files under [directory] (or the whole project) in path order. */
    fun contentFiles(
        directory: VirtualFile?,
        matcher: PathMatcher?,
    ): List<VirtualFile> {
        val found = mutableListOf<VirtualFile>()
        val visitor = { file: VirtualFile ->
            ProgressManager.checkCanceled()
            if (!file.isDirectory &&
                (matcher == null || matcher.matches(Path.of(file.name))) &&
                exclusion(file) == null
            ) {
                found += file
            }
            true
        }
        if (directory == null) index.iterateContent(visitor) else index.iterateContentUnderDirectory(directory, visitor)
        return found.distinct().sortedBy { display(it) }
    }

    suspend fun text(file: VirtualFile): String? {
        val (readable, cached) =
            readAction {
                val readable = file.isValid && exclusion(file) == null && !file.fileType.isBinary && file.length <= MAX_FILE_BYTES
                readable to if (readable) FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence else null
            }
        if (!readable) return null
        return cached?.toString() ?: withContext(Dispatchers.IO) { VfsUtilCore.loadText(file) }
    }

    private fun exclusion(file: VirtualFile): String? {
        if (ProjectDataPaths.isInternal(file)) return "That path contains private Insight data and is not available as project context."
        val ignore = ignore ?: return null
        val target = file.canonicalFile
        if (ignore.isIgnored(file) || (target != null && target != file && ignore.isIgnored(target))) {
            return "That path is ignored and is not available as project context."
        }
        if (hasCredentialName(file.path) || file.canonicalPath?.takeIf { it != file.path }?.let(::hasCredentialName) == true) {
            return "That path matches a credential filename pattern and is not available as project context."
        }
        return null
    }

    private fun hasCredentialName(path: String): Boolean =
        path.split('/').any {
            val name = it.lowercase()
            name.startsWith(".env") || name.endsWith(".pem") || name.endsWith(".key") || name.startsWith("id_rsa")
        }

    companion object {
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
    }
}

private abstract class ProjectTool(
    name: String,
    description: String,
    parameters: JsonObject,
) : ChatTool {
    final override val definition = LlmTool(name, description, parameters)

    protected fun JsonObject.string(name: String): String? {
        val value = get(name)?.takeUnless { it.isJsonNull } ?: return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw ToolInputException("$name must be a string")
        return value.asString.takeIf { it.isNotBlank() }
    }

    protected fun JsonObject.glob(): PathMatcher? =
        string("glob")?.let {
            try {
                FileSystems.getDefault().getPathMatcher("glob:$it")
            } catch (_: IllegalArgumentException) {
                throw ToolInputException("glob is not a valid pattern: $it")
            }
        }

    protected fun directory(
        files: ProjectFiles,
        path: String?,
    ): VirtualFile? =
        path?.let {
            files.resolve(it).also { dir -> if (!dir.isDirectory) throw ToolInputException("'$path' is a file, not a directory.") }
        }
}

private class ListFilesTool(
    private val files: ProjectFiles,
) : ProjectTool(
        "list_files",
        "List project source and resource files (build output and excluded folders are skipped). Returns project-relative paths, or absolute paths for content roots outside the project.",
        JsonSchemas.obj(
            "directory" to JsonSchemas.string(description = "Project-relative directory to list recursively. Omit for the whole project."),
            "glob" to JsonSchemas.string(description = "File-name pattern such as *.kt or *Test.java."),
            "max_results" to JsonSchemas.integer(description = "Maximum paths to return (default 200, at most 500)."),
            required = emptyList(),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val limit = (arguments.lenientInt("max_results") ?: 200).coerceIn(1, 500)
        val matcher = arguments.glob()
        return readAction {
            val found = files.contentFiles(directory(files, arguments.string("directory")), matcher)
            if (found.isEmpty()) {
                "No matching files."
            } else {
                found.take(limit).joinToString("\n") { files.display(it) } +
                    if (found.size > limit) "\n[${found.size - limit} more files not shown.]" else ""
            }
        }
    }
}

private class ReadFileTool(
    private val files: ProjectFiles,
) : ProjectTool(
        "read_file",
        "Read lines of a project text file. Each line is prefixed with its 1-based line number. Includes unsaved editor changes.",
        JsonSchemas.obj(
            "path" to JsonSchemas.string(description = "Project-relative file path, as returned by list_files or search_text."),
            "start_line" to JsonSchemas.integer(description = "First line to read, 1-based (default 1)."),
            "end_line" to
                JsonSchemas.integer(
                    description = "Last line to read, inclusive (default start_line + 79). At most $MAX_LINES lines per call.",
                ),
            required = listOf("path"),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val path = arguments.string("path") ?: throw ToolInputException("path is required")
        val trace = currentCoroutineContext()[FileTraceContext]?.trace
        val start = arguments.lenientInt("start_line") ?: 1
        val end = arguments.lenientInt("end_line") ?: (start + 79)
        if (start < 1 || end < start) throw ToolInputException("start_line must be at least 1 and not after end_line")
        val (file, displayPath) =
            readAction {
                val file = files.resolve(path)
                if (file.isDirectory) throw ToolInputException("'$path' is a directory; use list_files.")
                file to files.display(file)
            }
        val text = files.text(file) ?: throw ToolInputException("'$path' is binary or too large to read.")
        val lines = text.lines()
        if (start > lines.size) throw ToolInputException("'$path' has only ${lines.size} lines.")
        val last = minOf(end, lines.size, start + MAX_LINES - 1)
        val width = last.toString().length
        trace?.register(listOf(TraceFile(displayPath, project = text)))
        return "$displayPath (lines $start-$last of ${lines.size})\n" +
            (start..last).joinToString("\n") { "${it.toString().padStart(width)}| ${lines[it - 1]}" }
    }

    private companion object {
        const val MAX_LINES = 400
    }
}

private class SearchTextTool(
    private val files: ProjectFiles,
) : ProjectTool(
        "search_text",
        "Case-insensitive search across project text files, like grep -i. Returns path:line: text for each matching line.",
        JsonSchemas.obj(
            "query" to JsonSchemas.string(description = "Text to find; a Java regular expression when regex is true."),
            "regex" to JsonSchemas.boolean(description = "Treat query as a regular expression (default false)."),
            "directory" to JsonSchemas.string(description = "Project-relative directory to search. Omit for the whole project."),
            "glob" to JsonSchemas.string(description = "File-name pattern such as *.kt."),
            "max_results" to JsonSchemas.integer(description = "Maximum matching lines (default 50, at most 200)."),
            required = listOf("query"),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val query = arguments.string("query") ?: throw ToolInputException("query is required")
        val context = currentCoroutineContext()
        val trace = context[FileTraceContext]?.trace
        val limit = (arguments.lenientInt("max_results") ?: 50).coerceIn(1, 200)
        val matcher = arguments.glob()
        val isRegex = arguments.lenientBoolean("regex") == true
        val matches: (String) -> Boolean =
            if (isRegex) {
                val pattern =
                    try {
                        Regex(query, RegexOption.IGNORE_CASE)
                    } catch (e: PatternSyntaxException) {
                        throw ToolInputException("query is not a valid regular expression: ${e.description}")
                    }
                { line -> pattern.containsMatchIn(CancellableSearchInput(line) { context.ensureActive() }) }
            } else {
                { line -> line.contains(query, ignoreCase = true) }
            }
        val candidates =
            readAction {
                val dir = directory(files, arguments.string("directory"))
                val rawCandidates = files.contentFiles(dir, matcher).map { it to files.display(it) }
                prefilterSearchCandidates(files.project, rawCandidates, dir, query, isRegex)
            }
        val found = mutableListOf<String>()
        var more = false
        search@ for ((file, path) in candidates) {
            context.ensureActive()
            val text = files.text(file) ?: continue
            for ((index, line) in text.lineSequence().withIndex()) {
                context.ensureActive()
                if (!matches(line)) continue
                if (found.size == limit) {
                    more = true
                    break@search
                }
                trace?.register(listOf(TraceFile(path, project = text)))
                found += "$path:${index + 1}: ${line.trim().take(200)}"
            }
        }
        return if (found.isEmpty()) {
            "No matches for '$query'."
        } else {
            found.joinToString("\n") + if (more) "\n[More matches not shown; narrow the search.]" else ""
        }
    }
}

/**
 * Uses the IDE's trigram text search index to narrow non-regex [candidates] while preserving unsaved editor edits,
 * non-indexed files, short/punctuation queries without trigrams, dumb mode, and original path order.
 */
internal fun prefilterSearchCandidates(
    project: Project,
    candidates: List<Pair<VirtualFile, String>>,
    directory: VirtualFile?,
    query: String,
    regex: Boolean,
): List<Pair<VirtualFile, String>> {
    if (regex || candidates.isEmpty() || DumbService.isDumb(project)) return candidates
    val searchService = TextSearchService.getInstance()
    val scope =
        if (directory != null) {
            GlobalSearchScopesCore.directoryScope(project, directory, true)
        } else {
            GlobalSearchScope.projectScope(project)
        }
    val indexedMatches = hashSetOf<VirtualFile>()
    val result =
        try {
            searchService.processFilesWithText(query, { file ->
                indexedMatches.add(file)
                true
            }, scope)
        } catch (_: IndexNotReadyException) {
            return candidates
        }
    if (result != TextSearchService.TextSearchResult.FINISHED) return candidates
    val documents = FileDocumentManager.getInstance()
    return candidates.filter { (file, _) ->
        file in indexedMatches || documents.isFileModified(file) || !searchService.isInSearchableScope(file, project)
    }
}

/** Java's backtracking matcher repeatedly reads characters, even while stuck on one line. */
internal class CancellableSearchInput(
    private val text: CharSequence,
    private val checkCanceled: () -> Unit = { ProgressManager.checkCanceled() },
) : CharSequence {
    override val length: Int get() = text.length

    override fun get(index: Int): Char {
        checkCanceled()
        return text[index]
    }

    override fun subSequence(
        startIndex: Int,
        endIndex: Int,
    ): CharSequence = CancellableSearchInput(text.subSequence(startIndex, endIndex), checkCanceled)

    override fun toString(): String = text.toString()
}

/**
 * Shows a location to the user: opens the file in the editor, puts the caret on the line, and
 * selects the lines up to end_line when given. The chat keeps focus so the user can keep typing.
 */
private class OpenFileTool(
    private val files: ProjectFiles,
) : ProjectTool(
        "open_file",
        "Open a project file in the user's editor at a line, to show the user the code you are talking about. " +
            "Call it once you have found the relevant location, usually the most important one for your answer.",
        JsonSchemas.obj(
            "path" to JsonSchemas.string(description = "Project-relative file path, as returned by list_files or search_text."),
            "line" to JsonSchemas.integer(description = "1-based line to place the caret on (default 1)."),
            "end_line" to JsonSchemas.integer(description = "Last line to highlight, inclusive. Omit to only place the caret."),
            "column" to JsonSchemas.integer(description = "1-based column on line (default 1)."),
            required = listOf("path"),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val path = arguments.string("path") ?: throw ToolInputException("path is required")
        val line = arguments.lenientInt("line") ?: 1
        val endLine = arguments.lenientInt("end_line")
        val column = arguments.lenientInt("column") ?: 1
        if (line < 1 || column < 1) throw ToolInputException("line and column must be at least 1")
        if (endLine != null && endLine < line) throw ToolInputException("end_line must not be before line")
        // Validate before opening, so a bad call does not switch the user's editor and then fail.
        val file =
            readAction {
                files.resolve(path).also {
                    if (it.isDirectory) throw ToolInputException("'$path' is a directory; use list_files.")
                    if (it.fileType.isBinary) throw ToolInputException("'$path' is binary and cannot be shown at a line.")
                    val document =
                        FileDocumentManager.getInstance().getDocument(it)
                            ?: throw ToolInputException("'$path' cannot be opened in a text editor.")
                    val lineCount = maxOf(document.lineCount, 1)
                    if (line > lineCount) throw ToolInputException("'$path' has only $lineCount lines.")
                }
            }
        return onEdt {
            val project = files.project
            val editor =
                OpenFileDescriptor(project, file).openInTextEditor(focus = false)
                    ?: throw ToolInputException("'$path' cannot be opened in a text editor.")
            val document = editor.document
            // An empty document still has one (empty) line to point at.
            val lineCount = maxOf(document.lineCount, 1)
            if (line > lineCount) throw ToolInputException("'$path' has only $lineCount lines.")
            val last = minOf(endLine ?: line, lineCount)

            fun start(n: Int) = if (document.lineCount == 0) 0 else document.getLineStartOffset(n - 1)

            fun end(n: Int) = if (document.lineCount == 0) 0 else document.getLineEndOffset(n - 1)
            editor.caretModel.moveToOffset(minOf(start(line) + column - 1, end(line)))
            if (endLine != null) {
                editor.selectionModel.setSelection(start(line), end(last))
            } else {
                editor.selectionModel.removeSelection()
            }
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            val range = if (last > line) "lines $line-$last" else "line $line"
            "Opened ${files.display(file)} at $range in the user's editor."
        }
    }

    /** Runs inline when already on the EDT (as in platform tests), where dispatching to it would deadlock. */
    private suspend fun <T> onEdt(action: () -> T): T =
        if (ApplicationManager.getApplication().isDispatchThread) action() else withContext(Dispatchers.EDT) { action() }
}
