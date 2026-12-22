package dev.insight.callgraph

import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import dev.insight.core.PsiLines
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphResult
import dev.insight.graph.CallOccurrence
import dev.insight.graph.CallSite
import dev.insight.graph.GraphHierarchy
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import java.util.BitSet

/** A run of lines of a schematic; lines are 0-based document lines, both ends inclusive. */
sealed interface SchematicRow {
    val first: Int
    val last: Int
}

/** Source shown as it is: nothing on these lines leads further into the graph. */
data class CodeRow(
    override val first: Int,
    override val last: Int,
) : SchematicRow

/**
 * Lines that lead further into the graph: a declaration of [declared], one block led by its [headline] (the line naming it),
 * a line that calls [calls], or a line naming project types and properties. A line with calls at separate places, or
 * with such names, has one of [links] for each; otherwise its only link is the whole row.
 */
data class BlockRow(
    override val first: Int,
    override val last: Int,
    val headline: Int,
    val declared: Int?,
    val calls: List<Int>,
    val occurrences: List<CallOccurrence> = emptyList(),
    val links: List<SchematicLink> = listOf(SchematicLink(listOfNotNull(declared) + calls, null, occurrences)),
) : SchematicRow {
    val targets: List<Int> get() = listOfNotNull(declared) + calls

    /** The row's links are independent parts of its headline rather than the whole row. */
    val split: Boolean get() = links.size > 1 || links.any { it.reference }
}

/**
 * A clickable part of a block row leading to [targets]: [columns] of its headline (0-based, in the document line's own
 * characters). Null columns mean the whole row, or in a [BlockRow.split] row the calls whose place is unknown. A
 * [reference] link names its targets (types and properties) without calling them.
 */
data class SchematicLink(
    val targets: List<Int>,
    val columns: IntRange?,
    val occurrences: List<CallOccurrence> = emptyList(),
    val reference: Boolean = false,
)

/**
 * A function declared in a schematic's scope, read as one block; [headline] is the line naming it, and [columns] of
 * that line hold its name, when known.
 */
data class SchematicDeclaration(
    val id: Int,
    val first: Int,
    val last: Int,
    val headline: Int,
    val columns: IntRange? = null,
)

/** A call of graph symbol [callee] starting on [line]; [columns] of that line name the callee, when known. */
data class SchematicCall(
    val callee: Int,
    val line: Int,
    val occurrence: CallOccurrence? = null,
    val columns: IntRange? = null,
)

/** A mention of graph symbol [target], a type or property, at [columns] of [line]. */
data class SchematicReference(
    val target: Int,
    val line: Int,
    val columns: IntRange,
)

/**
 * A name of project symbol [target] at [columns] of [line], on any line of a scope read whole: a use of a type,
 * function, property, parameter or variable, or the name of a declaration inside the scope. A [reference] does not
 * call its target. A [definition] is the name declaring the scope itself: it leads to the scope's callers and users
 * rather than to the scope.
 */
data class SchematicMention(
    val target: Int,
    val line: Int,
    val columns: IntRange,
    val reference: Boolean = true,
    val definition: Boolean = false,
)

/**
 * A lossy reading of the file, class or function [scope]: [lines] are its source lines from document line
 * [firstLine], and [rows] cover them in order. [excerpts] hold the first line of each referenced declaration. [gaps] are
 * the code to summarize on demand; each code row lies in at most one, and a gap may hold blocks. [mentions] are only
 * read for a scope read whole, folded bodies included.
 */
class Schematic(
    val scope: Int,
    val file: VirtualFile,
    val firstLine: Int,
    val lines: List<String>,
    val rows: List<SchematicRow>,
    val excerpts: Map<Int, String> = emptyMap(),
    val gaps: List<GapUnit> = emptyList(),
    val mentions: List<SchematicMention> = emptyList(),
    val summarySpan: DeclarationSpan? = null,
) {
    fun text(line: Int): String = lines[line - firstLine]

    /** Declared and called symbols; referenced types and properties are only linked, never summarized from here. */
    val targets: List<Int> get() = rows.filterIsInstance<BlockRow>().flatMap { it.targets }.distinct()
}

/**
 * Rows covering lines [first]..[last]. Declarations fold into one block each and own the calls inside them; a line
 * with calls of its own becomes a block; the lines in between stay code. Nested or overlapping declarations keep the
 * outermost one. [references] become links of their own on block lines and on the headlines of declarations whose
 * name is placed; a line with only references becomes a block too.
 */
fun schematicRows(
    first: Int,
    last: Int,
    declarations: List<SchematicDeclaration>,
    calls: List<SchematicCall>,
    references: List<SchematicReference> = emptyList(),
): List<SchematicRow> {
    val folded = mutableListOf<SchematicDeclaration>()
    declarations.filter { it.last >= first && it.first <= last }.sortedWith(compareBy({ it.first }, { -it.last })).forEach { declaration ->
        if (folded.lastOrNull()?.let { declaration.first <= it.last } != true) {
            folded += declaration.copy(first = declaration.first.coerceAtLeast(first), last = declaration.last.coerceAtMost(last))
        }
    }
    val callsByLine =
        calls
            .filter { call -> call.line in first..last && folded.none { call.line in it.first..it.last } }
            .groupBy { it.line }
    val referencesByLine =
        references
            .filter { reference ->
                reference.line in first..last && folded.none { reference.line in it.first..it.last && reference.line != it.headline }
            }.groupBy { it.line }
    val declarationAt = folded.associateBy { it.first }
    val rows = mutableListOf<SchematicRow>()
    var code: Int? = null

    fun endCode(before: Int) {
        code?.let { rows += CodeRow(it, before - 1) }
        code = null
    }
    var line = first
    while (line <= last) {
        val declaration = declarationAt[line]
        val called = callsByLine[line]
        when {
            declaration != null -> {
                endCode(line)
                val headline = declaration.headline.coerceIn(declaration.first, declaration.last)
                // Types on the headline, such as parameter types, are links beside the declared name.
                val named = declaration.columns?.let { SchematicLink(listOf(declaration.id), it) }
                val mentioned =
                    named
                        ?.let {
                            referenceLinks(
                                referencesByLine[headline].orEmpty(),
                                listOf(it),
                                listOf(declaration.id),
                            )
                        }.orEmpty()
                rows +=
                    if (named != null && mentioned.isNotEmpty()) {
                        BlockRow(
                            declaration.first,
                            declaration.last,
                            headline,
                            declaration.id,
                            emptyList(),
                            links =
                                inOrder(
                                    listOf(named) + mentioned,
                                ),
                        )
                    } else {
                        BlockRow(declaration.first, declaration.last, headline, declaration.id, emptyList())
                    }
                line = declaration.last
            }
            called != null || line in referencesByLine -> {
                endCode(line)
                val callees = called.orEmpty().map { it.callee }.distinct()
                val occurrences = called.orEmpty().mapNotNull { it.occurrence }.distinct()
                val links = callLinks(called.orEmpty())
                val mentioned = referenceLinks(referencesByLine[line].orEmpty(), links, callees)
                rows +=
                    if (links.size > 1 ||
                        mentioned.isNotEmpty()
                    ) {
                        BlockRow(line, line, line, null, callees, occurrences, inOrder(links + mentioned))
                    } else {
                        BlockRow(line, line, line, null, callees, occurrences)
                    }
            }
            code == null -> code = line
        }
        line++
    }
    endCode(last + 1)
    return rows
}

/**
 * Links of one line's [calls], in source order: calls whose names overlap share a link, and calls whose place is
 * unknown share a last one.
 */
private fun callLinks(calls: List<SchematicCall>): List<SchematicLink> {
    fun link(
        columns: IntRange?,
        group: List<SchematicCall>,
    ) = SchematicLink(group.map { it.callee }.distinct(), columns, group.mapNotNull { it.occurrence }.distinct())
    return overlapping(calls.filter { it.columns != null }) { it.columns!! }.map { (columns, group) -> link(columns, group) } +
        listOfNotNull(calls.filter { it.columns == null }.takeIf { it.isNotEmpty() }?.let { link(null, it) })
}

/**
 * Links of one line's [references], leaving out names inside [taken] links and mentions of [targets] the line already
 * leads to, such as the class of a constructor call.
 */
private fun referenceLinks(
    references: List<SchematicReference>,
    taken: List<SchematicLink>,
    targets: List<Int>,
): List<SchematicLink> {
    val free =
        references.filter { reference ->
            reference.target !in targets &&
                taken.none { link ->
                    link.columns?.let { it.first <= reference.columns.last && reference.columns.first <= it.last } == true
                }
        }
    return overlapping(free) { it.columns }.map { (columns, group) ->
        SchematicLink(group.map { it.target }.distinct(), columns, reference = true)
    }
}

/** [items] in source order, grouped where their [columns] overlap. */
private fun <T> overlapping(
    items: List<T>,
    columns: (T) -> IntRange,
): List<Pair<IntRange, List<T>>> {
    val groups = mutableListOf<Pair<IntRange, MutableList<T>>>()
    for (item in items.sortedBy { columns(it).first }) {
        val range = columns(item)
        val last = groups.lastOrNull()
        if (last != null && range.first <= last.first.last) {
            groups[groups.lastIndex] = (last.first.first..maxOf(last.first.last, range.last)) to last.second.apply { add(item) }
        } else {
            groups += range to mutableListOf(item)
        }
    }
    return groups
}

/** Placed links in source order, then those whose place is unknown. */
private fun inOrder(links: List<SchematicLink>): List<SchematicLink> =
    links.filter { it.columns != null }.sortedBy { it.columns!!.first } + links.filter { it.columns == null }

/**
 * Columns of the name in [callee] (call source such as `store.save` or `Foo<T>`) within a call site, or null when it
 * is not on the site's first line. [siteStart] and [site] are the call's offset and text; [lineStart] and [lineEnd]
 * bound the line it starts on.
 */
fun calleeColumns(
    siteStart: Int,
    site: String,
    callee: String,
    lineStart: Int,
    lineEnd: Int,
): IntRange? {
    if (callee.isEmpty()) return null
    val at = site.indexOf(callee).takeIf { it >= 0 } ?: return null
    val name = IDENTIFIER.findAll(callee.substringBefore('<')).lastOrNull()?.range ?: callee.indices
    val start = siteStart + at + name.first
    val end = siteStart + at + name.last
    return if (start >= lineStart && end < lineEnd) (start - lineStart)..(end - lineStart) else null
}

/**
 * Columns of [occurrence]'s callee on the line it starts on, read from the current document text [chars]. The graph
 * keeps no copy of the call's text. The callee must start on the first line but may continue past it, as in
 * `new HashMap<\n String>()`, so the search extends beyond [lineEnd] by at most the callee's length.
 */
internal fun occurrenceCalleeColumns(
    occurrence: CallOccurrence,
    chars: CharSequence,
    lineStart: Int,
    lineEnd: Int,
): IntRange? {
    val start = occurrence.startOffset.coerceIn(lineStart, lineEnd.coerceAtMost(chars.length))
    val end = occurrence.endOffset.coerceIn(start, (lineEnd + occurrence.expression.length).coerceAtMost(chars.length))
    return calleeColumns(start, chars.subSequence(start, end).toString(), occurrence.expression, lineStart, lineEnd)
}

private val IDENTIFIER = Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*")

/**
 * Functions reachable from [roots] along [next], breadth first, with their distance from the nearest root (roots are
 * 0). Stops once [limit] functions are found, so the nearest are kept.
 */
fun reachable(
    roots: Collection<Int>,
    limit: Int,
    next: (Int) -> List<Int>,
): Map<Int, Int> {
    val depths = LinkedHashMap<Int, Int>()
    val pending = ArrayDeque<Int>()
    for (root in roots.distinct()) {
        if (depths.size >= limit) return depths
        depths[root] = 0
        pending += root
    }
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        for (other in next(id)) {
            if (other in depths) continue
            if (depths.size >= limit) return depths
            depths[other] = depths.getValue(id) + 1
            pending += other
        }
    }
    return depths
}

object SchematicBuilder {
    /**
     * Read action only. The schematic of [scope], or null when its source is gone. [calls] are CALL edges by caller,
     * with calls from locals attributed to their function (see `liftCalls`). [whole] also reads [Schematic.mentions],
     * which needs the scope expanded with its folded functions.
     */
    fun build(
        result: CallGraphResult,
        hierarchy: GraphHierarchy,
        calls: Map<Int, List<CallGraphEdge>>,
        scope: Int,
        whole: Boolean = false,
    ): Schematic? {
        val declaration =
            result.pointers
                .getOrNull(scope)
                ?.element
                ?.takeIf { it.isValid } ?: return null
        val element = explorationSource(declaration)
        val psiFile = element.containingFile ?: return null
        val virtualFile = psiFile.virtualFile ?: return null
        val document = PsiLines.document(psiFile)
        val (first, last) = lines(document, element.textRange)

        // Functions below the scope fold into declarations; everything between (classes, properties, locals) is read as
        // part of the scope, so their calls appear on its own lines.
        val declared = mutableListOf<Int>()
        val own = mutableListOf(scope)
        val pending = ArrayDeque(hierarchy.children[scope])
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id !in result.graph.nodes.indices) continue
            if (result.graph.nodes[id].unresolved) continue
            if (result.graph.nodes[id].kind == SymbolKind.FUNCTION) {
                declared += id
            } else {
                own += id
                pending.addAll(hierarchy.children[id])
            }
        }
        val declarations =
            declared.mapNotNull { id ->
                val declaration =
                    result.pointers
                        .getOrNull(id)
                        ?.element
                        ?.takeIf { it.isValid && it.containingFile == psiFile } ?: return@mapNotNull null
                val (start, end) = lines(document, declaration.textRange)
                val headline = document.getLineNumber(declaration.textOffset.coerceIn(0, document.textLength))
                val name = declarationNameRange(declaration, document)
                SchematicDeclaration(id, start, end, headline, name?.let { columns(document, it, headline) })
            }

        // Call sites are collected per class too: calls in methods belong to those methods.
        val callers = listOf(scope) + own.filter { it != scope && result.graph.nodes[it].kind == SymbolKind.CLASS }
        // Initializers and parameter defaults have an enclosing function/class as occurrence scope. Their own
        // source range still owns the calls the reader sees when opening the binding itself.
        val binding = result.graph.nodes[scope].kind !in setOf(SymbolKind.FILE, SymbolKind.CLASS, SymbolKind.FUNCTION)
        val lineStart = document.getLineStartOffset(first)
        val lineEnd = document.getLineEndOffset(last)
        val startOffset = if (whole) lineStart else element.textRange.startOffset
        val endOffset = if (whole) lineEnd else element.textRange.endOffset
        val sites =
            if (result.graph.projectGraph) {
                result.occurrences
                    .filter {
                        it.filePath == virtualFile.path &&
                            (binding || it.scope in callers) &&
                            it.startOffset >= startOffset &&
                            it.startOffset < endOffset
                    }.flatMap { occurrence ->
                        val line = document.getLineNumber(occurrence.startOffset.coerceIn(0, document.textLength))
                        val columns =
                            occurrenceCalleeColumns(
                                occurrence,
                                document.immutableCharSequence,
                                document.getLineStartOffset(line),
                                document.getLineEndOffset(line),
                            )
                        occurrence.displayTargets.map { SchematicCall(it, line, occurrence, columns) }
                    }
            } else {
                val callees = own.flatMap { calls[it].orEmpty() }.map { it.callee }.distinct()
                CallSiteAnalyzer.collect(result, callers, callees).values.flatten().filterIsInstance<CallSite>().map { site ->
                    val start =
                        site.startOffset ?: site.text?.takeIf { it.length < SITE_TEXT }?.let { site.offset - it.length } ?: site.offset
                    val line = document.getLineNumber(start.coerceIn(0, document.textLength))
                    // Only the callee is known here: find its simple name in the call's text.
                    val name =
                        result.graph.nodes[site.callee]
                            .name
                            .substringBefore('(')
                            .substringAfterLast('.')
                    val columns =
                        site.text?.takeIf { site.startOffset == start }?.let { text ->
                            calleeColumns(start, text, name, document.getLineStartOffset(line), document.getLineEndOffset(line))
                        }
                    SchematicCall(site.callee, line, columns = columns)
                }
            }

        // Only lines the reader sees are searched for references: folded bodies are never resolved.
        val shown =
            BitSet().apply {
                schematicRows(first, last, declarations, sites).forEach { row ->
                    if (row is BlockRow) {
                        set(row.headline)
                    } else {
                        set(
                            row.first,
                            row.last + 1,
                        )
                    }
                }
            }
        val references = references(result, document, element, shown, scope)
        val excerpts =
            references
                .map { it.target }
                .distinct()
                .mapNotNull { id -> excerpt(result, id)?.let { id to it } }
                .toMap()

        val text =
            (first..last).map { line ->
                document.getText(TextRange(document.getLineStartOffset(line), document.getLineEndOffset(line)))
            }
        // Gaps follow the language's statements and declarations, so code rows are cut where they begin and end.
        val rows = schematicRows(first, last, declarations, sites, references)
        val gaps = schematicGapUnits(element, document, rows)
        val mentions = if (whole) mentions(result, document, element, scope, lineStart, lineEnd) else emptyList()
        val range = element.textRange
        val summarySpan =
            if (whole && result.graph.nodes[scope].kind != SymbolKind.FILE) {
                val start = range.startOffset - lineStart
                DeclarationSpan(
                    start until (minOf(range.endOffset, lineEnd) - lineStart),
                    first,
                    start,
                    (declaration as? PsiNamedElement)?.name,
                )
            } else {
                null
            }
        return Schematic(scope, virtualFile, first, text, splitAtUnits(rows, gaps), excerpts, gaps, mentions, summarySpan)
    }

    /** Symbols whose mentions are links: what a type or a property is can be read from its declaration. */
    private val REFERENCED = setOf(SymbolKind.CLASS, SymbolKind.PROPERTY, SymbolKind.SYMBOL)

    /** Symbols a scope read whole links to: everything with a declaration of its own. */
    private val MENTIONED =
        setOf(
            SymbolKind.FILE,
            SymbolKind.CLASS,
            SymbolKind.FUNCTION,
            SymbolKind.PROPERTY,
            SymbolKind.PARAMETER,
            SymbolKind.VARIABLE,
            SymbolKind.SYMBOL,
        )

    /** Length at which [CallSiteAnalyzer] truncates [CallSite.text]. */
    private const val SITE_TEXT = 600

    private const val EXCERPT = 200

    /**
     * Mentions of project types and properties, other than [scope] itself, on [shown] lines of [element]. Imports are
     * skipped; locals and parameters are read where they are.
     */
    private fun references(
        result: CallGraphResult,
        document: Document,
        element: PsiElement,
        shown: BitSet,
        scope: Int,
    ): List<SchematicReference> {
        val id = graphIds(result, REFERENCED)
        val found = linkedSetOf<SchematicReference>()
        element.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element is PsiComment || ProjectGraphAnalyzer.relationKind(element) == RelationKind.IMPORT) return
                    val (start, end) = lines(document, element.textRange)
                    if (shown.nextSetBit(start).let { it < 0 || it > end }) return
                    for (reference in element.navigationReferences()) {
                        val range = referenceRange(reference) ?: continue
                        val line = document.getLineNumber(range.startOffset.coerceIn(0, document.textLength))
                        if (!shown[line]) continue
                        val columns = columns(document, range, line) ?: continue
                        for (target in resolveTargets(reference)) {
                            id(target)?.takeIf { it != scope }?.let { found += SchematicReference(it, line, columns) }
                        }
                    }
                    super.visitElement(element)
                }
            },
        )
        return found.toList()
    }

    /**
     * Every name of a project symbol on the shown lines of [element], other than [scope] itself: uses of what the scope
     * reaches, and the names of declarations inside it, so a nested function's parameters and the types in its body
     * lead on too. The scope's own name is a [SchematicMention.definition]; other uses of the scope are left out.
     * Comments are skipped.
     */
    private fun mentions(
        result: CallGraphResult,
        document: Document,
        element: PsiElement,
        scope: Int,
        lineStart: Int,
        lineEnd: Int,
    ): List<SchematicMention> {
        val id = graphIds(result, MENTIONED)
        val found = linkedSetOf<SchematicMention>()

        fun mention(
            target: Int,
            range: TextRange,
            declares: Boolean = false,
        ) {
            val definition = target == scope
            if (definition && !declares) return
            val line = document.getLineNumber(range.startOffset.coerceIn(0, document.textLength))
            val columns = columns(document, range, line) ?: return
            found += SchematicMention(target, line, columns, result.graph.nodes[target].kind != SymbolKind.FUNCTION, definition)
        }
        val container = ProjectGraphAnalyzer.shownContainer(element, TextRange(lineStart, lineEnd))
        container.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element is PsiComment ||
                        element.textRange.endOffset <= lineStart ||
                        element.textRange.startOffset >= lineEnd
                    ) {
                        return
                    }
                    val name = declarationNameRange(element, document)
                    if (name != null && name.startOffset >= lineStart && name.endOffset <= lineEnd) {
                        val target =
                            CallGraphLanguageSupport.EP_NAME.extensionList.firstNotNullOfOrNull { it.unwrapImport(element) } ?: element
                        id(target)?.let { mention(it, name, declares = target === element) }
                    }
                    for (reference in element.navigationReferences()) {
                        val range = referenceRange(reference) ?: continue
                        if (range.startOffset < lineStart || range.endOffset > lineEnd) continue
                        for (target in resolveTargets(reference)) id(target)?.let { mention(it, range) }
                    }
                    super.visitElement(element)
                }
            },
        )
        val filePath = element.containingFile?.virtualFile?.path
        for (occurrence in result.occurrences) {
            if (occurrence.filePath != filePath || occurrence.startOffset !in lineStart until lineEnd) continue
            val line = document.getLineNumber(occurrence.startOffset.coerceIn(0, document.textLength))
            val columns =
                occurrenceCalleeColumns(
                    occurrence,
                    document.immutableCharSequence,
                    document.getLineStartOffset(line),
                    document.getLineEndOffset(line),
                ) ?: continue
            for (target in occurrence.displayTargets) {
                if (target != scope && target in result.graph.nodes.indices) {
                    val node = result.graph.nodes[target]
                    if (node.inProject || node.unresolved) {
                        found += SchematicMention(target, line, columns, node.kind != SymbolKind.FUNCTION && !node.unresolved)
                    }
                }
            }
        }
        return found.toList()
    }

    private fun declarationNameRange(
        element: PsiElement,
        document: Document,
    ): TextRange? {
        if (element is PsiFile) return null
        (element as? PsiNameIdentifierOwner)?.nameIdentifier?.textRange?.let { return it }
        val named = element as? PsiNamedElement ?: return null
        val name = named.name?.takeIf { it.isNotEmpty() } ?: return null
        val offset = element.textOffset
        if (offset < 0 || offset + name.length > document.textLength) return null
        return if (document.charsSequence.subSequence(offset, offset + name.length).toString() == name) {
            TextRange(offset, offset + name.length)
        } else {
            null
        }
    }

    /**
     * Graph ids of the project declarations of [kinds] that PSI elements stand for, indexed one file at a time as
     * lookups reach it.
     */
    private fun graphIds(
        result: CallGraphResult,
        kinds: Set<SymbolKind>,
    ): (PsiElement) -> Int? {
        val candidates by lazy {
            result.graph.nodes
                .filter { it.kind in kinds && it.inProject && !it.unresolved }
                .groupBy { it.filePath }
        }
        val ids = HashMap<String, Map<Pair<Int, SymbolKind>, Int>>()
        return { target ->
            ProjectGraphAnalyzer.key(target)?.takeIf { it.third in kinds }?.let { (path, offset, kind) ->
                ids.getOrPut(path) {
                    candidates[path]
                        .orEmpty()
                        .mapNotNull { node ->
                            val key =
                                result.pointers
                                    .getOrNull(node.id)
                                    ?.element
                                    ?.takeIf { it.isValid }
                                    ?.let(ProjectGraphAnalyzer::key)
                            key?.let { (_, at, symbol) -> (at to symbol) to node.id }
                        }.toMap()
                }[offset to kind]
            }
        }
    }

    /** The trimmed line declaring [id], showing its value or shape without unfolding. */
    private fun excerpt(
        result: CallGraphResult,
        id: Int,
    ): String? {
        val element =
            result.pointers
                .getOrNull(id)
                ?.element
                ?.takeIf { it.isValid } ?: return null
        val file = element.containingFile ?: return null
        val document = PsiLines.document(file)
        val line = document.getLineNumber(element.textOffset.coerceIn(0, document.textLength))
        return document
            .getText(TextRange(document.getLineStartOffset(line), document.getLineEndOffset(line)))
            .trim()
            .let { if (it.length > EXCERPT) it.take(EXCERPT) + "…" else it }
            .ifEmpty { null }
    }

    /** Columns of a non-empty [range] that lies on [line], or null. */
    private fun columns(
        document: Document,
        range: TextRange,
        line: Int,
    ): IntRange? {
        if (range.isEmpty || range.startOffset < 0 || range.endOffset > document.textLength) return null
        val lineStart = document.getLineStartOffset(line)
        if (range.startOffset < lineStart || range.endOffset > document.getLineEndOffset(line)) return null
        return (range.startOffset - lineStart) until (range.endOffset - lineStart)
    }

    private fun lines(
        document: Document,
        range: TextRange,
    ): Pair<Int, Int> {
        val start = range.startOffset.coerceIn(0, document.textLength)
        val end = (range.endOffset - 1).coerceIn(start, document.textLength)
        return document.getLineNumber(start) to document.getLineNumber(end)
    }
}
