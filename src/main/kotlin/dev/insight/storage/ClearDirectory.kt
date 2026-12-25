package dev.insight.storage

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Deletes a review cache directory without importing marks: one of a closed project, whose workspace state is not
 * loaded, or a legacy project-local one, which never held marks the plugin reads. A symbolic link is removed
 * without touching its target, and links inside are never followed.
 */
@Throws(IOException::class)
internal fun clearDirectory(directory: Path) {
    if (Files.isSymbolicLink(directory)) {
        Files.deleteIfExists(directory)
        return
    }
    if (Files.notExists(directory, NOFOLLOW_LINKS)) return
    try {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    } catch (e: UncheckedIOException) {
        throw e.cause ?: e
    }
}
