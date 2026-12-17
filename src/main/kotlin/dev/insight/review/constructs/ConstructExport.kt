package dev.insight.review.constructs

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Supported formats for exporting the currently filtered list of construct locations. */
enum class ConstructExportFormat(
    val label: String,
    val extension: String,
    val defaultFileName: String,
) {
    MARKDOWN("Markdown", "md", "construct-locations.md"),
    PATHS_AND_LINES("Paths & lines", "txt", "construct-locations.txt"),
    JSON("JSON", "json", "construct-locations.json"),
}

/** One construct occurrence included in an export. */
data class ConstructExportEntry(
    val file: FileConstructs,
    val range: ConstructRange,
    val score: Double? = null,
)

/** Active filters and view context attached to an export. */
data class ConstructExportContext(
    /** Selected construct kinds; null when no kind filter applies. */
    val kinds: Set<ConstructKind>? = null,
    val changedOnly: Boolean = false,
    val isDiff: Boolean = false,
    val ignorePatterns: List<String> = emptyList(),
    /** Active search box filter; null when the search is empty. */
    val search: ConstructSearch? = null,
    val question: String? = null,
    val thresholdPercent: Int? = null,
    val rankedByScore: Boolean = false,
    val topicLabel: String? = null,
)

/** Formats [range] inside [path] as `path:line` or `path:start-end`. */
fun formatConstructLineRef(
    path: String,
    range: ConstructRange,
): String = if (range.startLine == range.endLine) "$path:${range.startLine}" else "$path:${range.startLine}-${range.endLine}"

/** Returns the default filename for saving an export in [format], optionally scoped to [topicLabel]. */
fun suggestedExportFileName(
    format: ConstructExportFormat,
    topicLabel: String? = null,
): String {
    if (topicLabel.isNullOrBlank()) return format.defaultFileName
    val slug =
        topicLabel
            .lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-')
            .ifEmpty { "locations" }
    return "construct-$slug.${format.extension}"
}

/** Formats [entries] and [context] in [format] for clipboard copy or file export. */
fun formatConstructExport(
    entries: List<ConstructExportEntry>,
    format: ConstructExportFormat,
    context: ConstructExportContext = ConstructExportContext(),
): String =
    when (format) {
        ConstructExportFormat.PATHS_AND_LINES -> formatPathsAndLines(entries)
        ConstructExportFormat.MARKDOWN -> formatMarkdown(entries, context)
        ConstructExportFormat.JSON -> formatJson(entries, context)
    }

private fun formatPathsAndLines(entries: List<ConstructExportEntry>): String {
    if (entries.isEmpty()) return ""
    return entries.joinToString("\n") { entry ->
        val ref = formatConstructLineRef(entry.file.path, entry.range)
        if (entry.range.side == ConstructSide.BEFORE) "$ref (removed)" else ref
    }
}

private fun formatMarkdown(
    entries: List<ConstructExportEntry>,
    context: ConstructExportContext,
): String {
    val count = entries.size
    val fileCount = entries.map { it.file.path }.distinct().size
    val lines = mutableListOf<String>()
    val topicPart = if (context.topicLabel != null) " — ${context.topicLabel}" else ""
    val occurrenceWord = if (count == 1) "occurrence" else "occurrences"
    val fileWord = if (fileCount == 1) "file" else "files"
    lines += "# Construct locations$topicPart ($count $occurrenceWord in $fileCount $fileWord)"

    val metadata = mutableListOf<String>()
    selectedKindLabels(context.kinds)?.let { metadata += "- Kinds: ${it.joinToString(", ").ifEmpty { "none" }}" }
    if (context.changedOnly) metadata += "- Scope: Changed lines only"
    if (context.ignorePatterns.isNotEmpty()) {
        metadata += "- Ignored: ${context.ignorePatterns.joinToString(", ") { "`$it`" }}"
    }
    context.search?.let {
        metadata +=
            "- Search: \"${it.query.trim()}\" in ${it.fields.sortedBy(ConstructSearchField::ordinal).joinToString(", ") { f -> f.label }}"
    }
    context.question?.let { q ->
        val suffix =
            buildString {
                context.thresholdPercent?.let { threshold ->
                    append(" (threshold ≥ $threshold%")
                    if (context.rankedByScore) append(", ranked by score")
                    append(")")
                }
            }
        metadata += "- Question: \"$q\"$suffix"
    }
    if (metadata.isNotEmpty()) {
        lines += ""
        lines += metadata
    }
    if (entries.isEmpty()) return lines.joinToString("\n")

    val rankedMode = context.rankedByScore && entries.any { it.score != null }
    if (rankedMode) {
        lines += ""
        entries.forEachIndexed { index, entry ->
            lines += "${index + 1}. ${formatMarkdownEntry(entry, context.isDiff, scoreBeforeLabel = true)}"
        }
    } else {
        val grouped = LinkedHashMap<String, MutableList<ConstructExportEntry>>()
        for (entry in entries) {
            grouped.getOrPut(entry.file.path) { mutableListOf() } += entry
        }
        for ((path, fileEntries) in grouped) {
            lines += ""
            lines += "## $path"
            for (entry in fileEntries) {
                lines += "- ${formatMarkdownEntry(entry, context.isDiff, scoreBeforeLabel = false)}"
            }
        }
    }
    return lines.joinToString("\n")
}

private fun formatMarkdownEntry(
    entry: ConstructExportEntry,
    isDiff: Boolean,
    scoreBeforeLabel: Boolean,
): String =
    buildString {
        val range = entry.range
        append("`").append(formatConstructLineRef(entry.file.path, range)).append("`")
        val scorePart = entry.score?.let { " (${(it * 100).toInt()}%)" }
        if (scoreBeforeLabel && scorePart != null) append(scorePart)
        append(" [${range.label}]")
        if (!scoreBeforeLabel && scorePart != null) append(scorePart)
        if (isDiff && range.inDiff) append(" [diff]")
        if (range.side == ConstructSide.BEFORE) append(" (removed)")
        if (range.summary.isNotBlank()) append(" — ${range.summary}")
    }

private fun formatJson(
    entries: List<ConstructExportEntry>,
    context: ConstructExportContext,
): String {
    val root = JsonObject()
    root.addProperty("totalOccurrences", entries.size)
    root.addProperty("totalFiles", entries.map { it.file.path }.distinct().size)
    context.topicLabel?.let { root.addProperty("topic", it) }

    val filters = JsonObject()
    context.kinds?.takeUnless { it.containsAll(ConstructKind.entries) }?.let { kinds ->
        val kindArray = JsonArray()
        ConstructKind.entries.filter { it in kinds }.forEach { kindArray.add(it.name) }
        filters.add("kinds", kindArray)
    }
    if (context.changedOnly) filters.addProperty("changedOnly", true)
    if (context.ignorePatterns.isNotEmpty()) {
        val ignoredArray = JsonArray()
        context.ignorePatterns.forEach(ignoredArray::add)
        filters.add("ignorePatterns", ignoredArray)
    }
    context.search?.let { search ->
        val searchObject = JsonObject()
        searchObject.addProperty("query", search.query.trim())
        val fieldArray = JsonArray()
        search.fields.sortedBy(ConstructSearchField::ordinal).forEach { fieldArray.add(it.name) }
        searchObject.add("fields", fieldArray)
        filters.add("search", searchObject)
    }
    context.question?.let { q ->
        filters.addProperty("question", q)
        context.thresholdPercent?.let { filters.addProperty("thresholdPercent", it) }
        filters.addProperty("rankedByScore", context.rankedByScore)
    }
    if (filters.size() > 0) {
        root.add("filters", filters)
    }

    val occurrences = JsonArray()
    for (entry in entries) {
        val range = entry.range
        val item = JsonObject()
        item.addProperty("path", entry.file.path)
        if (entry.file.absolutePath.isNotBlank()) {
            item.addProperty("absolutePath", entry.file.absolutePath)
        }
        item.addProperty("startLine", range.startLine)
        item.addProperty("endLine", range.endLine)
        item.addProperty("location", formatConstructLineRef(entry.file.path, range))
        item.addProperty("kind", range.kind.name)
        item.addProperty("label", range.label)
        if (range.summary.isNotBlank()) {
            item.addProperty("summary", range.summary)
        }
        item.addProperty("side", range.side.name)
        if (context.isDiff) {
            item.addProperty("inDiff", range.inDiff)
        }
        entry.score?.let { item.addProperty("score", it) }
        occurrences.add(item)
    }
    root.add("occurrences", occurrences)

    return GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()
        .toJson(root)
}
