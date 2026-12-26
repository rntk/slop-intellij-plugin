package dev.insight.review

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.logger
import dev.insight.model.reviewFingerprint
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

private val LOG = logger<ReviewDiskCache>()

private val LEGACY_MARKED = JsonPrimitive(ReviewDiskCache.LEGACY_MARKED_TEXT)

internal fun readJsonObject(file: Path): JsonObject? =
    try {
        JsonParser.parseString(Files.readString(file)) as? JsonObject
    } catch (_: JsonParseException) {
        null
    }

/**
 * The review marks older versions kept in the results files under [resultsDirectory], keyed by scope fingerprint. Only files
 * of [version] count. Files whose content cannot be parsed are skipped. Throws [IOException] if a candidate cannot be read.
 */
@Throws(IOException::class)
internal fun readLegacyMarks(
    resultsDirectory: Path,
    version: Int,
): Map<String, Set<String>> {
    val attributes =
        try {
            Files.readAttributes(resultsDirectory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return emptyMap()
        }
    if (attributes.isSymbolicLink) return emptyMap()
    if (!attributes.isDirectory) throw IOException("Expected a review results directory at $resultsDirectory")
    val files =
        Files.list(resultsDirectory).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".json") }.toList()
        }
    return files
        .mapNotNull { file ->
            if (!Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) return@mapNotNull null
            // Damaged content will not heal on a retry and only the regenerable cache can overwrite it, so skip it rather
            // than block every save and clear. I/O failures still propagate and the import is retried.
            val root =
                try {
                    readJsonObject(file)
                } catch (e: CharacterCodingException) {
                    LOG.warn("Skipping undecodable legacy review results at $file", e)
                    return@mapNotNull null
                } ?: run {
                    LOG.warn("Skipping unparseable legacy review results at $file")
                    return@mapNotNull null
                }
            if (root["version"] != JsonPrimitive(version)) return@mapNotNull null
            val slot = (root["fingerprint"] as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return@mapNotNull null
            val reviewed = (root["value"] as? JsonObject)?.get(ReviewDiskCache.LEGACY_REVIEWED) as? JsonObject ?: return@mapNotNull null
            val keys = reviewed.entrySet().filter { (_, value) -> value == LEGACY_MARKED }.mapTo(LinkedHashSet()) { it.key }
            // The store keys a scope by the fingerprint that also names its results file.
            if (keys.isEmpty()) null else reviewFingerprint(slot) to keys
        }.toMap()
}
