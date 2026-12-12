package dev.insight.codereview

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import dev.insight.diff.ReviewFile
import dev.insight.diff.SemanticChanges
import dev.insight.diff.SemanticMetrics

/**
 * Parses [files] as current-state files (empty before side) and counts [dev.insight.diff.Metric]s per file and per
 * declaration. Each file is read in its own smart read action so a write only restarts the file being parsed.
 */
internal suspend fun countCodeMetrics(
    project: Project,
    files: List<CodeFile>,
): SemanticChanges {
    val metrics = SemanticMetrics(project)
    return SemanticChanges(
        files.map { file ->
            val whole = ReviewFile(file.path, file.absolutePath, null, "added", "", file.fingerprint, before = "", after = file.text)
            smartReadAction(project) { metrics.file(whole) }
        },
    )
}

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
