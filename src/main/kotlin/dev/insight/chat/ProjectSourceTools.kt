package dev.insight.chat

import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import dev.insight.agent.ChatTool
import dev.insight.agent.FileTraceContext
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.SourcePoint
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolInputException
import dev.insight.agent.TraceFile
import dev.insight.agent.openFileTool
import dev.insight.agent.projectContextTools
import dev.insight.agent.sourcePointDefinition
import dev.insight.agent.sourcePointTool
import dev.insight.llm.LlmTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * Tools for project content files; excluded directories such as build output are skipped. Paths are project-relative.
 * Lookups use cancellable read actions, and presentation tools open locations without modifying files.
 */
fun projectTools(project: Project): List<ChatTool> = projectTools(project, SourcePoints(project, "Project chat"))

internal fun projectTools(
    project: Project,
    sourcePoints: SourcePoints,
): List<ChatTool> {
    val files = ProjectSandbox(project)
    return projectContextTools(project) +
        listOf(
            openFileTool(files),
            sourcePointTool { point ->
                showProjectSource(project, sourcePoints, point)
            },
        )
}

/** The definitions of [projectTools], in its order. */
internal val projectToolDefinitions: List<LlmTool>
    get() = ProjectToolDefinitions.CONTEXT + listOf(ProjectToolDefinitions.OPEN_FILE, sourcePointDefinition())

/** Shared by project chat and review chats when a location is outside the captured snapshot. */
internal suspend fun showProjectSource(
    project: Project,
    sourcePoints: SourcePoints,
    point: SourcePoint,
    validate: () -> Unit = {},
): String {
    if (point.side == SourceSide.BEFORE) {
        throw ToolInputException(
            "${point.path} has no before-side in this snapshot. Omit side to show current project content.",
        )
    }
    val files = ProjectSandbox(project)
    val (file, path) =
        readAction {
            val file = files.resolve(point.path)
            if (file.isDirectory) throw ToolInputException("${point.path} is a directory; use list_files.")
            file to files.display(file)
        }
    val text = files.text(file) ?: throw ToolInputException("${point.path} is binary or too large to read.")
    currentCoroutineContext()[FileTraceContext]?.trace?.let { trace ->
        withContext(Dispatchers.IO) { trace.register(listOf(TraceFile(path, project = text))) }
    }
    val location = point.copy(path = path, side = null)
    val result = sourcePoints.show(location, { text }, validate)
    return "$result Current project content (including unsaved edits)."
}
