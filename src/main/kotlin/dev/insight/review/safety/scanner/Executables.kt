package dev.insight.review.safety.scanner

import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * The file that runs as [executable]: an absolute path, or a plain name found in [searchPath]. Relative paths, also in
 * [searchPath], are ignored, so a file in the scanned directory can never be what runs. Does disk I/O.
 */
fun findExecutable(
    executable: String,
    searchPath: String? = System.getenv("PATH"),
    windows: Boolean = File.separatorChar == '\\',
): Path? {
    if (executable.isBlank()) return null
    return try {
        val given = Path.of(executable)
        val suffixes = if (windows && '.' !in given.fileName.toString()) listOf(".exe", ".cmd", ".bat") else listOf("")
        val directories =
            when {
                given.isAbsolute -> listOf(null)
                given.nameCount > 1 -> emptyList()
                else ->
                    searchPath
                        .orEmpty()
                        .split(File.pathSeparatorChar)
                        .filter { it.isNotBlank() }
                        .map { Path.of(it) }
                        .filter { it.isAbsolute }
            }
        directories
            .asSequence()
            .flatMap { directory -> suffixes.asSequence().map { (directory?.resolve(executable) ?: given).withSuffix(it) } }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    } catch (_: InvalidPathException) {
        null
    }
}

private fun Path.withSuffix(suffix: String): Path = if (suffix.isEmpty()) this else resolveSibling(fileName.toString() + suffix)
