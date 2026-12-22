package dev.insight.codereview

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Supported formats for exporting the blocks the heatmap matched to the query. */
internal enum class HeatmapExportFormat(
    val label: String,
    val extension: String,
    val defaultFileName: String,
) {
    MARKDOWN("Markdown", "md", "code-heatmap.md"),
    PATHS_AND_LINES("Paths & lines", "txt", "code-heatmap.txt"),
    JSON("JSON", "json", "code-heatmap.json"),
}

/** One matched block with its probability of matching the query. */
internal data class HeatExportEntry(
    val block: HeatBlock,
    val score: Double,
)

/** The question and view settings an export answers. */
internal data class HeatExportContext
    @JvmOverloads
    constructor(
        val query: String,
        val thresholdPercent: Int,
        /** Blocks the heatmap shows, matched or not. */
        val totalBlocks: Int,
        val scopeLabel: String? = null,
        val title: String = "Code heatmap",
        val referenceLabel: String? = null,
    )

/** The blocks of [files] at or above [threshold], best first, ready to export. */
internal fun heatExportEntries(
    files: List<HeatFile>,
    scores: Map<String, Double>,
    threshold: Double,
): List<HeatExportEntry> = heatHits(files, scores, threshold).map { HeatExportEntry(it, scores.getValue(it.id)) }

/** Formats [block] as `path:start-end`, or `path:line` for a one-line block. */
internal fun formatHeatLineRef(block: HeatBlock): String =
    if (block.lines.first == block.lines.last) {
        "${block.filePath}:${block.lines.first}"
    } else {
        "${block.filePath}:${block.lines.first}-${block.lines.last}"
    }

/** The default filename for saving an export in [format]. */
internal fun suggestedHeatmapFileName(format: HeatmapExportFormat): String = format.defaultFileName

/** Formats [entries] and [context] in [format] for the clipboard or a file; Markdown and JSON carry the code of each block. */
internal fun formatHeatmapExport(
    entries: List<HeatExportEntry>,
    format: HeatmapExportFormat,
    context: HeatExportContext,
): String =
    when (format) {
        HeatmapExportFormat.PATHS_AND_LINES -> entries.joinToString("\n") { formatHeatLineRef(it.block) }
        HeatmapExportFormat.MARKDOWN -> formatMarkdown(entries, context)
        HeatmapExportFormat.JSON -> formatJson(entries, context)
    }

private fun percent(score: Double) = (score * 100).toInt()

private fun formatMarkdown(
    entries: List<HeatExportEntry>,
    context: HeatExportContext,
): String {
    val lines = mutableListOf<String>()
    val fileCount = entries.map { it.block.filePath }.distinct().size
    val blockWord = if (entries.size == 1) "block" else "blocks"
    val fileWord = if (fileCount == 1) "file" else "files"
    lines += "# ${context.title} (${entries.size} $blockWord in $fileCount $fileWord)"
    lines += ""
    context.referenceLabel?.takeIf { it.isNotBlank() }?.let { lines += "- Reference: $it" }
    lines += "- Query: \"${context.query}\""
    lines += "- Threshold: ≥ ${context.thresholdPercent}% (${entries.size} of ${context.totalBlocks} blocks), best first"
    context.scopeLabel?.takeIf { it.isNotBlank() }?.let { lines += "- Scope: $it" }
    for ((index, entry) in entries.withIndex()) {
        val block = entry.block
        lines += ""
        val kind = block.kind?.let { " (${it.unit})" }.orEmpty()
        lines += "## ${index + 1}. `${formatHeatLineRef(block)}` — ${percent(entry.score)}%"
        lines += "${block.name}$kind"
        val code = block.code
        val fence = "`".repeat(maxOf(3, longestBacktickRun(code) + 1))
        lines += ""
        lines += fence +
            block.filePath
                .substringAfterLast('.', "")
                .takeIf { '/' !in it }
                .orEmpty()
        lines += code
        lines += fence
    }
    return lines.joinToString("\n")
}

private fun longestBacktickRun(text: String): Int = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0

private fun formatJson(
    entries: List<HeatExportEntry>,
    context: HeatExportContext,
): String {
    val root = JsonObject()
    root.addProperty("query", context.query)
    root.addProperty("thresholdPercent", context.thresholdPercent)
    root.addProperty("totalBlocks", context.totalBlocks)
    root.addProperty("totalMatches", entries.size)
    context.scopeLabel?.takeIf { it.isNotBlank() }?.let { root.addProperty("scope", it) }
    context.referenceLabel?.takeIf { it.isNotBlank() }?.let { root.addProperty("reference", it) }
    val matches = JsonArray()
    for (entry in entries) {
        val block = entry.block
        matches.add(
            JsonObject().apply {
                addProperty("path", block.filePath)
                if (block.absolutePath.isNotBlank()) addProperty("absolutePath", block.absolutePath)
                addProperty("startLine", block.lines.first)
                addProperty("endLine", block.lines.last)
                addProperty("location", formatHeatLineRef(block))
                addProperty("declaration", block.name)
                block.kind?.let { addProperty("kind", it.unit) }
                addProperty("score", entry.score)
                addProperty("code", block.code)
            },
        )
    }
    root.add("matches", matches)
    return GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()
        .toJson(root)
}
