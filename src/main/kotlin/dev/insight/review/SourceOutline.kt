package dev.insight.review

import dev.insight.callgraph.DeclarationSpan
import dev.insight.graph.SymbolKind
import dev.insight.model.RadarSymbolKind
import dev.insight.model.RadarSymbols
import dev.insight.model.ReviewSource

/**
 * One declaration of a parsed file. [kind] is the most specific [RadarSymbolKind] (an interface rather than a class);
 * [symbols] counts every lens inside it, itself included, so a class's functions include its methods.
 */
data class OutlineDeclaration(
    val kind: RadarSymbolKind,
    val name: String,
    /** 1-based lines, inclusive. */
    val lines: IntRange,
    /** UTF-8 bytes of the declaration's text. */
    val bytes: Int,
    val symbols: RadarSymbols,
    val children: List<OutlineDeclaration> = emptyList(),
    val summarySpan: DeclarationSpan? = null,
    /** Character offsets into the captured file, inclusive. */
    val offsets: IntRange? = null,
    val symbolKind: SymbolKind? = null,
)

/** A parsed file's declaration tree and import statement ranges. */
data class SourceOutline(
    val declarations: List<OutlineDeclaration>,
    /** 1-based lines of complete import statements, including grouped import delimiters. */
    val importRanges: List<IntRange>,
) {
    constructor(declarations: List<OutlineDeclaration>) : this(declarations, emptyList())

    companion object {
        val EMPTY = SourceOutline(emptyList())
    }
}

/** A file's counts and outline from one PSI walk. */
data class SourceStructure(
    val symbols: RadarSymbols,
    val outline: SourceOutline,
)

/**
 * Outlines parsed on demand, since an outline per file in scope would hold every declaration in memory. Implementations
 * parse the captured text, never the live file, so outlines match the counts.
 */
interface SourceOutlines {
    /** The outline already parsed for [file]; [SourceOutline.EMPTY] when parsing found nothing or failed. */
    fun cached(file: ReviewSource): SourceOutline?

    /** Parses [file] in the background, then calls [done] on the UI thread; at once when already cached. */
    fun load(
        file: ReviewSource,
        done: () -> Unit,
    )
}

/** Container declarations of an outline that decompose into their child members when they have any. */
internal val OUTLINE_CONTAINER_KINDS =
    setOf(
        RadarSymbolKind.CLASS,
        RadarSymbolKind.INTERFACE,
        RadarSymbolKind.ENUM,
        RadarSymbolKind.STRUCT,
        RadarSymbolKind.OBJECT,
        RadarSymbolKind.IMPL,
    )
