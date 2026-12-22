package dev.insight.diff.git

import com.intellij.openapi.util.text.StringUtil
import dev.insight.InsightBundle

/** The NUL-delimited pathspec file content `git commit --pathspec-from-file --pathspec-file-nul` reads. */
internal fun commitPathspecBytes(relativePaths: List<String>): ByteArray =
    relativePaths.joinToString("") { "$it\u0000" }.toByteArray(Charsets.UTF_8)

/** [lines] as the HTML body of an error notification, one per line, with markup in them escaped. */
internal fun notificationBody(lines: List<String>): String = lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }

/** The targets that lie in one [repository]: [files] counts picked files, while [paths] holds both names of a renamed file. */
internal class RepositoryTargets<R, P>(
    val repository: R,
) {
    var files = 0
    val paths = mutableListOf<P>()
}

/**
 * The paths of each of [targets] under the repository [repositoryOf] finds for any of them, and how many targets lie outside every
 * repository.
 */
internal fun <R : Any, P> groupTargets(
    targets: List<List<P>>,
    repositoryOf: (P) -> R?,
): Pair<List<RepositoryTargets<R, P>>, Int> {
    val result = LinkedHashMap<R, RepositoryTargets<R, P>>()
    var outside = 0
    for (paths in targets) {
        val repository = paths.firstNotNullOfOrNull(repositoryOf)
        if (repository == null) {
            outside++
            continue
        }
        val group = result.getOrPut(repository) { RepositoryTargets(repository) }
        group.files++
        group.paths += paths
    }
    return result.values.toList() to outside
}

/** What a Git action tells the user once it ran. */
internal sealed interface GitRunReport {
    data class Done(
        val message: String,
    ) : GitRunReport

    data class Failed(
        val lines: List<String>,
    ) : GitRunReport
}

/**
 * The report of a Git action over the repositories that [succeeded] and [failed] (with their errors), leaving [outside] files in no
 * repository out. [done] describes the files and repositories that succeeded; [name] names a repository.
 */
internal fun <R, P> gitRunReport(
    succeeded: List<RepositoryTargets<R, P>>,
    failed: List<Pair<RepositoryTargets<R, P>, String>>,
    outside: Int,
    done: (files: Int, repositories: Int) -> String,
    name: (R) -> String,
): GitRunReport {
    val skipped = if (outside == 0) null else InsightBundle.message("context.action.git.outside", outside)
    return when {
        succeeded.isEmpty() && failed.isEmpty() ->
            GitRunReport.Failed(listOf(InsightBundle.message("context.action.git.no.repository")))
        failed.isEmpty() ->
            GitRunReport.Done(listOfNotNull(done(succeeded.sumOf { it.files }, succeeded.size), skipped).joinToString(" "))
        else ->
            GitRunReport.Failed(
                succeeded.map { "${name(it.repository)}: ${done(it.files, 1)}" } +
                    failed.map { (group, error) ->
                        "${name(group.repository)}: " + InsightBundle.message("context.action.git.failed", group.files, error)
                    } + listOfNotNull(skipped),
            )
    }
}
