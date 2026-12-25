package dev.insight.codereview

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import dev.insight.diff.DeclarationMetrics
import dev.insight.diff.FileMetrics
import dev.insight.diff.SemanticChanges
import dev.insight.diff.SemanticMetrics
import dev.insight.diff.SourceMetrics
import dev.insight.model.CodeFile
import dev.insight.model.CodeSnapshot

/**
 * Parses [files] and counts [dev.insight.diff.Metric]s per file and per declaration.
 * Each file is read in its own smart read action so a write only restarts the file being parsed.
 */
internal suspend fun measureCodeFiles(
    project: Project,
    files: List<CodeFile>,
    checkCanceled: () -> Unit = {},
): List<SourceMetrics> {
    val metrics = SemanticMetrics(project)
    return files.map { file ->
        checkCanceled()
        smartReadAction(project) { metrics.measure(file.path, file.text, file.absolutePath) }
    }
}

/** Converts single-source measurements into [SemanticChanges] for the code review views. */
internal fun codeMetrics(files: List<SourceMetrics>): SemanticChanges =
    SemanticChanges(
        files.map { file ->
            if (file.skipped != null) {
                FileMetrics(file.path, "current", null, null, emptyList(), file.skipped)
            } else {
                val declarations =
                    file.declarations
                        .map { (declaration, vector) ->
                            DeclarationMetrics(
                                file.path,
                                declaration.qualifiedName,
                                declaration.kind,
                                declaration.lines.first,
                                null,
                                vector,
                            )
                        }.sortedBy { it.line }
                FileMetrics(file.path, "current", null, file.metrics.orEmpty(), declarations)
            }
        },
    )

/**
 * Parses [files] and counts [dev.insight.diff.Metric]s per file and per declaration.
 * Each file is read in its own smart read action so a write only restarts the file being parsed.
 */
internal suspend fun countCodeMetrics(
    project: Project,
    files: List<CodeFile>,
): SemanticChanges = codeMetrics(measureCodeFiles(project, files))

/**
 * Computes repository-relative Git pathspecs for the reviewed [snapshot].
 * Returns an empty list when the entire [repository] is in scope.
 */
internal fun trendPathSpecs(
    repository: String,
    snapshot: CodeSnapshot,
): List<String> {
    val normalizedRepo = normalizePath(repository)
    if (normalizedRepo.isEmpty()) return emptyList()

    fun repoRelative(absPath: String): String? {
        val norm = normalizePath(absPath)
        if (norm == normalizedRepo) return ""
        val prefix = if (normalizedRepo == "/") "/" else "$normalizedRepo/"
        return if (norm.startsWith(prefix)) norm.removePrefix(prefix) else null
    }

    if (snapshot.scope.filePaths != null) {
        return snapshot.files
            .mapNotNull { repoRelative(it.absolutePath) }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    val scopeRel =
        snapshot.scope.absolutePath
            .takeIf { it.isNotEmpty() }
            ?.let(::repoRelative)
    return if (scopeRel.isNullOrEmpty()) emptyList() else listOf(scopeRel)
}

private fun normalizePath(path: String): String {
    val slashed = path.replace('\\', '/')
    return if (slashed.length > 1) slashed.trimEnd('/') else slashed
}
