package dev.insight.codereview

import com.google.gson.JsonObject
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolRegistry
import dev.insight.llm.CODE_AS_DATA
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.model.RadarSymbolKind
import dev.insight.model.RadarSymbols
import dev.insight.model.ReviewSource
import dev.insight.model.reviewFingerprint
import dev.insight.prompts.PromptTemplates
import dev.insight.review.OUTLINE_CONTAINER_KINDS
import dev.insight.review.OutlineDeclaration
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.ReviewTopics
import dev.insight.review.SourceOutline
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.TopicEvidence
import dev.insight.review.buildSummaryTree
import dev.insight.review.findSourceGaps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.TreeMap

private val LOG = logger<DeepTopicSource>()

/** Virtual kind identifier for uncovered code snippets outside parsed declarations. */
internal const val UNKNOWN_GAP_KIND = "UNKNOWN_GAP"

/** Reader- and model-facing kind label for an uncovered code gap. */
internal const val UNKNOWN_GAP_UNIT = "unknown gap"

/**
 * One PSI declaration (or file-level fallback) presented as a [ReviewSource], so the shared topic pipeline and topic
 * views classify and display granular code symbols instead of whole files.
 *
 * With a [CodeFile] as [sourceFile], pass null texts: both are then read from it on demand, which may read the disk and
 * throws when the captured text is no longer available.
 */
class DeepTopicSource internal constructor(
    override val path: String,
    override val filePath: String,
    override val absolutePath: String,
    val qualifiedName: String,
    val symbolKind: RadarSymbolKind?,
    val lines: IntRange,
    fileText: String?,
    text: String?,
    override val symbolCounts: RadarSymbols?,
    override val fingerprint: String,
    val firstLine: Int = lines.first,
    val sourceFile: ReviewSource? = null,
    /** The imports of an import block, whose topic is derived from them rather than classified. */
    internal val imports: List<DeepTopicImport> = emptyList(),
    val isGap: Boolean = false,
    /** `lines.last` of the preceding import atom in the same file when only blank/comment/statement lines lie between them; 0 otherwise. */
    internal val importNeighbourLine: Int = 0,
) : ReviewSource {
    private val heldFileText: String? = fileText
    private val heldText: String? = text

    /** The whole file's text; null when unknown. */
    val fileText: String? get() = heldFileText ?: sourceFile?.text

    override val text: String? get() = heldText ?: (sourceFile as? CodeFile)?.lines(lines)

    override val textNeedsMaterialization: Boolean get() = heldText == null && sourceFile?.textNeedsMaterialization == true

    /** Kind identifier stored in [DeepTopicsIndex] and hashed into [indexHash] and [fingerprint]. */
    internal val indexKind: String? get() = if (isGap) UNKNOWN_GAP_KIND else symbolKind?.name

    /** Human- and prompt-facing kind label: PSI unit, `"unknown gap"`, or `"file"`. */
    internal val kindLabel: String get() = if (isGap) UNKNOWN_GAP_UNIT else symbolKind?.unit ?: "file"

    /** Hashed while the text is at hand, so matching saved topics reads no source. */
    internal val indexHash: String = reviewFingerprint("deep-topic", qualifiedName, indexKind.orEmpty(), this.text.orEmpty())

    override val facts: List<String>
        get() =
            listOfNotNull(
                if (isGap) UNKNOWN_GAP_UNIT else symbolKind?.unit,
                if (lines.first == lines.last) "line ${lines.first}" else "lines ${lines.first}-${lines.last}",
            )
}

/** The text of [read] for a view, or why it is unavailable when the file changed since it was loaded. */
internal inline fun shownSourceText(read: () -> String?): String? =
    try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        e.message
    }

/** Callable declarations: a function/method is the smallest classified unit. */
internal val DEEP_TOPIC_CALLABLE_KINDS =
    setOf(
        RadarSymbolKind.FUNCTION,
        RadarSymbolKind.CONSTRUCTOR,
        RadarSymbolKind.TEST,
    )

/**
 * Extracts granular [DeepTopicSource] atoms from [outline] for a single file.
 *
 * When [targetLines] is provided (for example, a picked class or function), the matching declaration is located first:
 * container declarations with children decompose into their member atoms, while leaf declarations emit themselves.
 * If no matching declaration is found in [outline], a single fallback unit for [targetLines] is emitted.
 */
internal fun extractDeepTopicUnitsFromOutline(
    filePath: String,
    absolutePath: String,
    text: String,
    outline: SourceOutline?,
    sourceFile: ReviewSource? = null,
    targetLines: IntRange? = null,
    targetName: String? = null,
    importRanges: List<IntRange> = outline?.importRanges.orEmpty(),
): List<DeepTopicSource> {
    val allLines = text.split('\n').let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }
    val totalLines = allLines.size.coerceAtLeast(1)
    val usedKeys = HashSet<String>()

    fun uniqueKey(base: String): String {
        var key = base
        var copy = 2
        while (!usedKeys.add(key)) key = "$base #${copy++}"
        return key
    }

    fun sliceLines(range: IntRange): Pair<IntRange, String> {
        if (allLines.isEmpty()) return 1..1 to ""
        val first = range.first.coerceIn(1, totalLines)
        val last = range.last.coerceIn(first, totalLines)
        return (first..last) to allLines.subList(first - 1, last).joinToString("\n")
    }

    fun buildUnit(
        qualifiedName: String,
        kind: RadarSymbolKind?,
        rawRange: IntRange,
        symbols: RadarSymbols?,
        isFileFallback: Boolean = false,
        isGap: Boolean = false,
    ): DeepTopicSource {
        val (clampedRange, snippet) = sliceLines(rawRange)
        val baseKey =
            when {
                isFileFallback -> filePath
                isGap -> "$filePath#gap:${clampedRange.first}"
                else -> "$filePath#$qualifiedName:${clampedRange.first}"
            }
        val codeFile = sourceFile as? CodeFile
        val kindKey = (if (isGap) UNKNOWN_GAP_KIND else kind?.name).orEmpty()
        return DeepTopicSource(
            path = uniqueKey(baseKey),
            filePath = filePath,
            absolutePath = absolutePath,
            qualifiedName = qualifiedName,
            symbolKind = kind,
            lines = clampedRange,
            fileText = text.takeIf { codeFile == null },
            text = snippet.takeIf { codeFile == null },
            symbolCounts = symbols,
            fingerprint = reviewFingerprint(filePath, qualifiedName, kindKey, snippet),
            firstLine = clampedRange.first,
            sourceFile = sourceFile,
            isGap = isGap,
        )
    }

    val result = mutableListOf<DeepTopicSource>()
    val containerHeaderLines = HashSet<Int>()
    // Adjacent file-level code must not change a container's gaps when the whole file is indexed.
    val gapOwners = TreeMap<Int, String>()
    val fileName = filePath.substringAfterLast('/')

    fun emitDeclaration(
        decl: OutlineDeclaration,
        owners: List<String>,
        explicitTarget: Boolean = false,
    ) {
        val qName = (owners + decl.name).joinToString(".")
        when {
            decl.kind in DEEP_TOPIC_CALLABLE_KINDS -> {
                result += buildUnit(qName, decl.kind, decl.lines, decl.symbols)
            }
            decl.kind in OUTLINE_CONTAINER_KINDS -> {
                gapOwners[decl.lines.first] = qName
                val before = result.size
                val nextOwners = owners + decl.name
                for (child in decl.children) emitDeclaration(child, nextOwners, explicitTarget = false)
                gapOwners[decl.lines.last + 1] = owners.joinToString(".").ifEmpty { fileName }
                if (result.size > before) {
                    containerHeaderLines += decl.lines.first
                } else {
                    result += buildUnit(qName, decl.kind, decl.lines, decl.symbols)
                }
            }
            explicitTarget -> {
                result += buildUnit(qName, decl.kind, decl.lines, decl.symbols)
            }
        }
    }

    fun appendGaps(bounds: IntRange) {
        val gaps =
            findSourceGaps(
                allLines,
                result.map { it.lines } + importRanges,
                bounds = bounds,
                ignoredLines = containerHeaderLines,
                splitBefore = gapOwners.keys,
                sourcePath = filePath,
            )
        for (gapRange in gaps) {
            val gapOwner = gapOwners.floorEntry(gapRange.first)?.value ?: fileName
            result += buildUnit("$gapOwner ($UNKNOWN_GAP_UNIT)", null, gapRange, null, isGap = true)
        }
    }

    if (targetLines != null) {
        val match = findTargetDeclaration(outline?.declarations.orEmpty(), targetLines, targetName)
        if (match != null) {
            val (owners, decl) = match
            emitDeclaration(decl, owners, explicitTarget = true)
            if (decl.kind in OUTLINE_CONTAINER_KINDS && result.isNotEmpty()) {
                appendGaps(decl.lines)
                result.sortWith(compareBy({ it.lines.first }, { it.lines.last }))
            }
        } else {
            val fallbackName = targetName?.takeIf { it.isNotBlank() } ?: filePath.substringAfterLast('/')
            result += buildUnit(fallbackName, null, targetLines, null)
        }
        return result
    }

    val declarations = outline?.declarations.orEmpty()
    for (decl in declarations) emitDeclaration(decl, emptyList())
    if (result.isNotEmpty()) {
        appendGaps(1..totalLines)
        result.sortWith(compareBy({ it.lines.first }, { it.lines.last }))
    } else if (text.isNotBlank()) {
        result += buildUnit(filePath.substringAfterLast('/'), null, 1..totalLines, null, isFileFallback = true)
    }
    return result
}

private fun findTargetDeclaration(
    declarations: List<OutlineDeclaration>,
    targetLines: IntRange,
    targetName: String?,
): Pair<List<String>, OutlineDeclaration>? {
    data class Match(
        val owners: List<String>,
        val decl: OutlineDeclaration,
        val score: Int,
        val span: Int,
    )

    var best: Match? = null

    fun visit(
        list: List<OutlineDeclaration>,
        owners: List<String>,
    ) {
        for (decl in list) {
            val exactLines = decl.lines == targetLines
            val overlaps = decl.lines.first <= targetLines.last && decl.lines.last >= targetLines.first
            val nameMatches = targetName != null && decl.name == targetName
            val score =
                when {
                    exactLines && nameMatches -> 4
                    overlaps && nameMatches -> 3
                    exactLines -> 2
                    else -> 0
                }
            if (score > 0) {
                val span = (decl.lines.last - decl.lines.first).coerceAtLeast(0)
                val current = best
                if (current == null || score > current.score || (score == current.score && span < current.span)) {
                    best = Match(owners, decl, score, span)
                }
            }
            if (decl.children.isNotEmpty()) visit(decl.children, owners + decl.name)
        }
    }
    visit(declarations, emptyList())
    return best?.let { it.owners to it.decl }
}

/**
 * The atoms to show, and every declaration of their files by absolute path; they differ when a single symbol is targeted.
 * The index matches saved entries against [fileUnits], so overloads outside the target keep their entries. [imports] are
 * the import blocks of whole files, whose topics are derived rather than classified or saved.
 */
internal class DeepTopicExtraction(
    val units: List<DeepTopicSource>,
    val fileUnits: Map<String, List<DeepTopicSource>>,
    val outlinedFiles: Set<String>,
    val imports: List<DeepTopicSource> = emptyList(),
)

/** Extracts [file]'s atoms from [outline], and its whole set of declarations when a symbol is targeted. */
internal fun deepTopicExtraction(
    file: CodeFile,
    outline: SourceOutline?,
    targetLines: IntRange?,
    targetName: String?,
    imports: List<DeepTopicImport> = emptyList(),
    text: String = file.text,
): DeepTopicExtraction {
    val importRanges = outline?.importRanges.orEmpty().ifEmpty { imports.map { it.statement } }
    val all =
        extractDeepTopicUnitsFromOutline(
            file.path,
            file.absolutePath,
            text,
            outline,
            sourceFile = file,
            importRanges = importRanges,
        )
    val units =
        if (targetLines == null) {
            all
        } else {
            extractDeepTopicUnitsFromOutline(
                file.path,
                file.absolutePath,
                text,
                outline,
                sourceFile = file,
                targetLines = targetLines,
                targetName = targetName,
                importRanges = importRanges,
            )
        }
    val outlinedFiles = if (outline != null) setOf(file.absolutePath) else emptySet()
    // Without an outline, one fallback atom covers the whole file, imports included.
    val importUnits =
        if (targetLines != null || outline == null) {
            emptyList()
        } else {
            deepTopicImportUnits(file, imports, all.map { it.lines }, text)
        }
    return DeepTopicExtraction(units, mapOf(file.absolutePath to all), outlinedFiles, importUnits)
}

/**
 * Parses each [CodeFile] with PSI [codeStructure] in a short per-file read action and extracts its granular
 * [DeepTopicSource] units.
 */
internal suspend fun extractDeepTopicUnits(
    project: Project,
    files: List<CodeFile>,
    targetLines: IntRange? = null,
    targetName: String? = null,
): DeepTopicExtraction =
    withContext(Dispatchers.Default) {
        val units = mutableListOf<DeepTopicSource>()
        val fileUnits = HashMap<String, List<DeepTopicSource>>()
        val outlinedFiles = HashSet<String>()
        val imports = mutableListOf<DeepTopicSource>()
        val fileTypeManager = FileTypeManager.getInstance()
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val name = file.path.substringAfterLast('/')
            val type = fileTypeManager.getFileTypeByFileName(name)
            val text = file.text
            val outline =
                readAction {
                    try {
                        codeStructure(project, name, type, text)?.outline
                    } catch (e: Throwable) {
                        if (e is ControlFlowException || e is CancellationException) throw e
                        LOG.warn("Could not parse PSI outline for ${file.path}", e)
                        null
                    }
                }
            val fileImports =
                if (targetLines != null || outline == null) {
                    emptyList()
                } else {
                    readAction {
                        try {
                            scanDeepTopicImports(project, file, type, text)
                        } catch (e: Throwable) {
                            if (e is ControlFlowException || e is CancellationException) throw e
                            LOG.warn("Could not read the imports of ${file.path}", e)
                            emptyList()
                        }
                    }
                }
            val extraction = deepTopicExtraction(file, outline, targetLines, targetName, fileImports, text)
            units += extraction.units
            fileUnits += extraction.fileUnits
            outlinedFiles += extraction.outlinedFiles
            imports += extraction.imports
        }
        DeepTopicExtraction(units, fileUnits, outlinedFiles, imports)
    }

internal const val DEEP_TOPIC_CONCURRENCY = 4
internal const val DEEP_TOPIC_TOOL_ROUNDS = 8
internal const val DEEP_TOPIC_ATTEMPTS = 3
internal const val DEEP_TOPIC_MAX_CHARS = 8_000
internal const val DEEP_TOPIC_HEAD_LINES = 30
internal const val DEEP_TOPIC_HEAD_MAX_CHARS = 3_000
internal const val DEEP_TOPIC_HEAD_LINE_CHARS = 200

/**
 * Builds the JSON evidence sent to the model for one [DeepTopicSource] atom: its file path, qualified symbol name,
 * PSI kind, line range, numbered code (truncated if over [DEEP_TOPIC_MAX_CHARS]), and file head when the symbol starts
 * below line 1 (bounded by [DEEP_TOPIC_HEAD_MAX_CHARS], with `file_head_cut` set when shortened).
 */
internal fun deepTopicEvidence(
    source: ReviewSource,
    offerTools: Boolean = true,
): TopicEvidence {
    val unit = source as DeepTopicSource
    val rawCode = unit.text.orEmpty()
    val codeLines = rawCode.split('\n')
    val maxLineNum = unit.lines.first + codeLines.size - 1
    val numWidth = maxLineNum.toString().length.coerceAtLeast(1)
    val numbered = StringBuilder()
    var cutAtLine: Int? = null
    for ((index, line) in codeLines.withIndex()) {
        val lineNum = unit.lines.first + index
        val formatted = "${lineNum.toString().padStart(numWidth)} | $line"
        if (numbered.isNotEmpty() && numbered.length + 1 + formatted.length > DEEP_TOPIC_MAX_CHARS) {
            cutAtLine = lineNum
            break
        }
        if (numbered.isNotEmpty()) numbered.append('\n')
        if (formatted.length > DEEP_TOPIC_MAX_CHARS) {
            numbered.append(formatted.take(DEEP_TOPIC_MAX_CHARS))
            cutAtLine = lineNum
            break
        }
        numbered.append(formatted)
    }

    val fields =
        linkedMapOf<String, Any?>(
            "path" to unit.filePath,
            "symbol" to unit.qualifiedName,
            "kind" to unit.kindLabel,
            "lines" to "${unit.lines.first}-${unit.lines.last}",
            "code" to numbered.toString(),
        )
    if (cutAtLine != null) fields["code_cut_at_line"] = cutAtLine

    val fileText = unit.fileText
    if (fileText != null) {
        val all = fileText.split('\n')
        fields["file_lines"] = all.size
        if (unit.lines.first > 1) {
            val headCount = minOf(DEEP_TOPIC_HEAD_LINES, unit.lines.first - 1)
            if (headCount > 0) {
                val (head, headCut) = numberedHead(all.take(headCount))
                fields["file_head"] = head
                if (headCut) fields["file_head_cut"] = true
            }
        }
    }
    return TopicEvidence(fields, cut = offerTools || cutAtLine != null)
}

/**
 * Numbers the file's first [lines] within [DEEP_TOPIC_HEAD_MAX_CHARS], shortening long lines to [DEEP_TOPIC_HEAD_LINE_CHARS]
 * with an ellipsis; true when anything was left out.
 */
private fun numberedHead(lines: List<String>): Pair<String, Boolean> {
    val width = lines.size.toString().length
    val head = StringBuilder()
    var cut = false
    for ((index, line) in lines.withIndex()) {
        val shown =
            if (line.length > DEEP_TOPIC_HEAD_LINE_CHARS) {
                cut = true
                line.take(DEEP_TOPIC_HEAD_LINE_CHARS) + "…"
            } else {
                line
            }
        val formatted = "${(index + 1).toString().padStart(width)} | $shown"
        if (head.length + 1 + formatted.length > DEEP_TOPIC_HEAD_MAX_CHARS) return head.toString() to true
        if (head.isNotEmpty()) head.append('\n')
        head.append(formatted)
    }
    return head.toString() to cut
}

internal val DEEP_TOPIC_SYSTEM: String by lazy {
    PromptTemplates.render("deep-topic-system.md", mapOf("CODE_AS_DATA" to CODE_AS_DATA))
}

/** Topic under which the optional project lookup tools are registered; the model loads them with search_tools. */
internal const val DEEP_TOPIC_TOOLS_TOPIC = "reading, listing, and searching other project files"

/**
 * Classifies atoms with [complete]. [tools] are registered under [DEEP_TOPIC_TOOLS_TOPIC] rather than sent with every
 * request, so self-contained symbols only carry the search_tools schema.
 */
internal fun deepTopicGenerator(
    complete: CompletionFn,
    tools: List<ChatTool>,
    system: String = DEEP_TOPIC_SYSTEM,
): ReviewTopicGenerator =
    ReviewTopicGenerator(
        complete = complete,
        readTool = null,
        attempts = DEEP_TOPIC_ATTEMPTS,
        system = system,
        evidence = { source, _ -> deepTopicEvidence(source, offerTools = tools.isNotEmpty()) },
        concurrency = DEEP_TOPIC_CONCURRENCY,
        registry = tools.takeIf { it.isNotEmpty() }?.let { ToolRegistry().register(DEEP_TOPIC_TOOLS_TOPIC, it) },
        maxToolRounds = DEEP_TOPIC_TOOL_ROUNDS,
    )

/** The reason an answer gives beside its topic, trimmed, or null. */
internal fun deepTopicReason(answer: JsonObject): String? =
    answer
        .get("reason")
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.take(600)

/** Summaries for [units] whose only texts are the reasons the classification gave, keyed by unit path. */
internal fun deepTopicReasons(
    units: List<ReviewSource>,
    reasons: Map<String, String>,
): ReviewSummaries = deepTopicReasons(deepTopicReasonTree(units), reasons)

/** The summary tree of [units]; build it once per extraction and pass it to [deepTopicReasons] for each change of reasons. */
internal fun deepTopicReasonTree(units: List<ReviewSource>): ReviewSummaryTree = buildSummaryTree(units, rootLabel = "Deep topics")

/** Summaries over a prebuilt [tree] whose only texts are [reasons], keyed by unit path. */
internal fun deepTopicReasons(
    tree: ReviewSummaryTree,
    reasons: Map<String, String>,
): ReviewSummaries {
    val texts =
        tree.fileNodes
            .mapNotNull { node ->
                reasons[node.path]?.let { node.id to Summary(listOf(SummarySegment(it))) }
            }.toMap()
    return ReviewSummaries(tree, texts)
}

/** Topics for [units], keeping the labels of [previous] whose units are unchanged. */
internal fun deepTopicsFor(
    units: List<ReviewSource>,
    previous: ReviewTopics?,
): ReviewTopics = previous?.retainedIn(units) ?: ReviewTopics(units)
