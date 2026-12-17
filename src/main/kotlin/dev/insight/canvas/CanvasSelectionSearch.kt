package dev.insight.canvas

import com.intellij.openapi.application.readAction
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.CancellableSearchInput
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.prefilterSearchCandidates
import dev.insight.chat.rankChatFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.regex.Pattern

internal data class CanvasSearchMatch(
    val file: VirtualFile,
    val path: String,
    val line: Int? = null,
    val column: Int? = null,
    val preview: String = "",
)

internal suspend fun findCanvasSelectionMatches(
    sandbox: ProjectSandbox,
    selection: String,
    sourceFile: VirtualFile?,
    sourceLines: IntRange?,
): List<CanvasSearchMatch> =
    withContext(Dispatchers.Default) {
        val query = StringUtil.convertLineSeparators(selection.trim())
        if (query.isEmpty()) return@withContext emptyList()
        val candidates = readAction { sandbox.contentFiles(null, null).map { it to sandbox.display(it) } }
        val filesByPath = candidates.associate { (file, path) -> path to file }
        val context = coroutineContext
        val fileQuery = query.trim('"', '\'', '`')
        val names =
            if (fileQuery.isBlank() || '\n' in fileQuery || fileQuery.length > 1024) {
                emptyList()
            } else {
                rankChatFiles(fileQuery, filesByPath.keys.toList(), SEARCH_LIMIT) { context.ensureActive() }
                    .map { CanvasSearchMatch(filesByPath.getValue(it), it) }
            }
        val contentCandidates =
            readAction { prefilterSearchCandidates(sandbox.project, candidates, null, query, regex = false) }
        val pattern = Pattern.compile(query, Pattern.LITERAL or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
        val matches = names.toMutableList()
        for ((file, path) in contentCandidates) {
            context.ensureActive()
            val text =
                try {
                    sandbox.text(file)?.let { StringUtil.convertLineSeparators(it) }
                } catch (_: IOException) {
                    null
                } ?: continue
            val matcher = pattern.matcher(CancellableSearchInput(text) { context.ensureActive() })
            var lastLine = -1
            while (matcher.find()) {
                val offset = matcher.start()
                val line = StringUtil.offsetToLineNumber(text, offset)
                if (line == lastLine || (file == sourceFile && sourceLines?.contains(line) == true)) continue
                lastLine = line
                val startOfLine = text.lastIndexOf('\n', offset - 1) + 1
                val endOfLine = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
                val previewStart = maxOf(startOfLine, offset - PREVIEW_LENGTH / 3)
                val preview = text.substring(previewStart, minOf(endOfLine, previewStart + PREVIEW_LENGTH)).trim()
                matches.add(CanvasSearchMatch(file, path, line, offset - startOfLine, preview))
                if (matches.size == names.size + SEARCH_LIMIT) return@withContext matches
            }
        }
        matches
    }

private const val SEARCH_LIMIT = 25
private const val PREVIEW_LENGTH = 100
