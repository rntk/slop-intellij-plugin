package dev.insight.review.wall

import dev.insight.core.WHITESPACE_RUN
import dev.insight.review.FileSummaries
import java.awt.Point
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * One painted row of a wall block. Diff rows keep `git diff`'s `+`, `-` or space marker in [text] and their line on each side in
 * [old] and [new]; a [Kind.SOURCE] row is a plain file line whose number, [new], is painted in a gutter before it.
 */
internal data class WallLine(
    val kind: Kind,
    val text: String,
    val old: Int? = null,
    val new: Int? = null,
) {
    /** How a row paints: hunk headers and notes muted, added and removed rows tinted, context and source rows plain. */
    enum class Kind { HUNK, CONTEXT, ADDED, REMOVED, NOTE, SOURCE }

    companion object {
        /** Line [number] of a source file, with tabs expanded so monospace columns line up. */
        fun source(
            number: Int,
            text: String,
        ) = WallLine(Kind.SOURCE, text.replace("\t", "    "), new = number)
    }
}

/**
 * One file of a wall: its [path], which keys its place, state and chats; the [title] its header names, folder muted; quiet
 * [stats] after it, such as a diff's line counts; and the rows to paint.
 */
internal data class WallBlock
    @JvmOverloads
    constructor(
        val path: String,
        val title: String,
        /** Painted after the title, such as `+3 −1`; empty for none. */
        val stats: String,
        val lines: List<WallLine>,
        /** Rows cut by the line cap; the client's own view of the file shows them. */
        val hiddenLines: Int,
        /** The cut rows the client still has, which the skim column shows after [lines]; empty when it has none. */
        val more: List<WallLine> = emptyList(),
        /** Loads additional cut rows up to [maxSkimLines] when rows exist beyond [lines] and [more]. */
        val loadMore: ((maxSkimLines: Int) -> WallBlock)? = null,
    ) {
        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is WallBlock &&
                        path == other.path &&
                        title == other.title &&
                        stats == other.stats &&
                        lines == other.lines &&
                        hiddenLines == other.hiddenLines &&
                        more == other.more
                )

        override fun hashCode(): Int {
            var result = path.hashCode()
            result = 31 * result + title.hashCode()
            result = 31 * result + stats.hashCode()
            result = 31 * result + lines.hashCode()
            result = 31 * result + hiddenLines
            result = 31 * result + more.hashCode()
            return result
        }
    }

/**
 * How a wall lays its blocks out: [CARDS], a pannable masonry of movable, height-capped blocks; or [SKIM], one column of blocks
 * as wide as the page and as tall as their whole body, with sticky headers, read top to bottom like `git diff`.
 */
enum class WallMode { CARDS, SKIM }

/** [block] as the skim column shows it: its rows and the cut rows the client kept, with only the rest noted as hidden. */
internal fun wallSkimBlock(block: WallBlock): WallBlock {
    val skimLoader = block.loadMore?.let { loader -> { limit: Int -> wallSkimBlock(loader(limit)) } }
    return if (block.more.isEmpty()) {
        if (skimLoader == null) block else block.copy(loadMore = skimLoader)
    } else {
        block.copy(
            lines = block.lines + block.more,
            hiddenLines = (block.hiddenLines - block.more.size).coerceAtLeast(0),
            more = emptyList(),
            loadMore = skimLoader,
        )
    }
}

/** Materializes remaining rows of [block] up to [maxSkimLines] (all remaining rows by default) when [WallBlock.loadMore] is available. */
internal fun wallLoadMoreLines(
    block: WallBlock,
    maxSkimLines: Int = Int.MAX_VALUE,
): WallBlock = block.loadMore?.invoke(maxSkimLines) ?: block

/**
 * The width (at 100%) of the skim column's blocks in a viewport [viewportWidth] wide at [zoom]: the page less a [gap] each side and
 * the [tab] hanging off each block's right edge, never narrower than [minWidth].
 */
internal fun wallSkimWidth(
    viewportWidth: Int,
    zoom: Double,
    gap: Int,
    tab: Int,
    minWidth: Int,
): Int = ((viewportWidth / zoom).toInt() - 2 * gap - tab).coerceAtLeast(minWidth)

/**
 * Where a block's header paints, from its top, in the skim column: at the top of its part in view, [visibleTop], while the block
 * scrolls under the viewport's top edge, but never into the block's last [headerHeight] pixels of its [height].
 */
internal fun wallStickyOffset(
    visibleTop: Int,
    height: Int,
    headerHeight: Int,
): Int = visibleTop.coerceIn(0, (height - headerHeight).coerceAtLeast(0))

/**
 * Whether a [summary] band stays pinned under a block's [header] while its rows scroll beneath it, given the [room] the block
 * shows at once (all at 100%). A summary taking more than half the room under the header scrolls away with the rows instead, so
 * they keep space to be read; with no limit on the room ([room] null) nothing scrolls under the summary anyway.
 */
internal fun wallPinsSummary(
    summary: Int,
    header: Int,
    room: Int?,
): Boolean = summary > 0 && (room == null || summary * 2 <= room - header)

/** The first of the ascending [tops] below [current], or the last above it when not [forward]; null past the end. */
internal fun wallNextTop(
    tops: List<Int>,
    current: Int,
    forward: Boolean,
): Int? = if (forward) tops.firstOrNull { it > current + 1 } else tops.lastOrNull { it < current - 1 }

/** The files a wall shows: [paths] in their order, or every file of its review when null, under [title]. */
data class WallScope(
    val paths: List<String>?,
    val title: String,
)

/**
 * What a wall shows: [scope] names it and keeps its layout; [blocks] are its eager files, in order; [summaries] holds the
 * file summaries and the files whose summary is being written. When [blockFor]
 * is provided, [allPaths] lists every file in order and blocks are constructed lazily for loaded paths.
 */
internal data class WallContent(
    val scope: WallScope,
    val blocks: List<WallBlock>,
    val summaries: FileSummaries = FileSummaries(),
    val allPaths: List<String> = blocks.map { it.path },
    val blockFor: ((String) -> WallBlock?)? = null,
)

/** A block's size or a placed block, in pixels. */
internal data class WallRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/** Pixel measures of the wall's monospace text, so sizing needs no font. */
internal data class WallMetrics(
    val charWidth: Int,
    val lineHeight: Int,
    val headerHeight: Int,
    val padding: Int,
    val gap: Int,
)

/** Counts non-trailing-empty lines in [text] (ignoring one final `\n` or `\r\n`) without allocating substrings. */
internal fun countWallSourceLines(text: String): Int {
    if (text.isEmpty()) return 0
    val effectiveEnd =
        when {
            text.endsWith("\r\n") -> text.length - 2
            text.endsWith('\n') -> text.length - 1
            else -> text.length
        }
    if (effectiveEnd <= 0) return 0
    var count = 1
    var pos = 0
    while (true) {
        val nl = text.indexOf('\n', pos)
        if (nl < 0 || nl >= effectiveEnd) break
        count++
        pos = nl + 1
    }
    return count
}

/** The source rows of [text], numbered from [firstLine], at most [maxLines] of them; a final line break adds no row. */
internal fun wallSourceLines(
    text: String,
    firstLine: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
): List<WallLine> {
    if (maxLines <= 0 || text.isEmpty()) return emptyList()
    val effectiveEnd =
        when {
            text.endsWith("\r\n") -> text.length - 2
            text.endsWith('\n') -> text.length - 1
            else -> text.length
        }
    if (effectiveEnd <= 0) return emptyList()
    val result = ArrayList<WallLine>(minOf(maxLines, 64))
    var start = 0
    var index = 0
    while (start <= effectiveEnd && result.size < maxLines) {
        val nl = text.indexOf('\n', start)
        val lineEnd = if (nl < 0 || nl > effectiveEnd) effectiveEnd else nl
        val cleanEnd = if (lineEnd > start && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        result += WallLine.source(firstLine + index, text.substring(start, cleanEnd))
        index++
        if (nl < 0 || nl >= effectiveEnd) break
        start = nl + 1
    }
    return result
}

/** The characters [block]'s line-number gutter takes: its widest number and a space, or none without source rows. */
internal fun wallGutterChars(block: WallBlock): Int =
    block.lines
        .filter { it.kind == WallLine.Kind.SOURCE }
        .maxOfOrNull { it.new ?: 0 }
        ?.let { it.toString().length + 1 } ?: 0

/**
 * The width every block shares, fitting the longest row of [blocks] between [minChars] and [maxChars] characters. One width keeps
 * the masonry columns aligned; longer rows are clipped.
 */
internal fun wallBlockWidth(
    blocks: List<WallBlock>,
    metrics: WallMetrics,
    minChars: Int = 60,
    maxChars: Int = 96,
): Int {
    val longest =
        blocks.maxOfOrNull { block ->
            maxOf(block.title.length + 12, (block.lines.maxOfOrNull { it.text.length } ?: 0) + wallGutterChars(block))
        } ?: 0
    return longest.coerceIn(minChars, maxChars) * metrics.charWidth + 2 * metrics.padding
}

/** The height of [block]: its header, its rows and a row noting the cut lines or an empty file. */
internal fun wallBlockHeight(
    block: WallBlock,
    metrics: WallMetrics,
): Int {
    val rows = block.lines.size + if (block.hiddenLines > 0 || block.lines.isEmpty()) 1 else 0
    return metrics.headerHeight + rows * metrics.lineHeight + 2 * metrics.padding
}

/**
 * Packs blocks of [width] and [heights] into [columns] masonry columns, each in turn into the shortest column, so the scope's
 * order still reads left to right and top to bottom.
 */
internal fun wallLayout(
    heights: List<Int>,
    width: Int,
    columns: Int,
    gap: Int,
): List<WallRect> {
    val count = columns.coerceAtMost(heights.size).coerceAtLeast(1)
    val bottoms = IntArray(count) { gap }
    return heights.map { height ->
        val column = bottoms.indices.minBy { bottoms[it] }
        WallRect(gap + column * (width + gap), bottoms[column], width, height).also { bottoms[column] += height + gap }
    }
}

/** The size the placed [rects] cover from the origin, with a [gap] margin right and below. */
internal fun wallExtent(
    rects: List<WallRect>,
    gap: Int,
): WallRect = WallRect(0, 0, (rects.maxOfOrNull { it.x + it.width } ?: 0) + gap, (rects.maxOfOrNull { it.y + it.height } ?: 0) + gap)

/**
 * How many columns spread the wall over a viewport of [viewportWidth] × [viewportHeight]: at least as many as fit its width, and
 * when the wall would still be taller than the viewport, up to [maxColumns] to bring the wall's shape closest to the viewport's,
 * so zooming out shows all of it.
 */
internal fun wallColumns(
    heights: List<Int>,
    width: Int,
    gap: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    maxColumns: Int = 12,
): Int {
    if (heights.isEmpty()) return 1
    val limit = minOf(heights.size, maxColumns).coerceAtLeast(1)
    val fit = ((viewportWidth - gap) / (width + gap)).coerceIn(1, limit)
    if (viewportWidth <= 0 || viewportHeight <= 0) return fit

    fun extent(columns: Int) = wallExtent(wallLayout(heights, width, columns, gap), gap)
    if (extent(fit).height <= viewportHeight) return fit
    val target = viewportWidth.toDouble() / viewportHeight
    return (fit..limit).minBy { columns -> extent(columns).let { abs(ln(it.width.toDouble() / it.height / target)) } }
}

internal const val WALL_MIN_ZOOM = 0.1
internal const val WALL_MAX_ZOOM = 3.0

/** The least zoom the wall picks by itself, where text stays readable. */
internal const val WALL_MIN_AUTO_ZOOM = 0.6

internal fun wallClampZoom(zoom: Double): Double = zoom.coerceIn(WALL_MIN_ZOOM, WALL_MAX_ZOOM)

/** [zoom] scaled by [factor] and clamped, stopping at 100% when the step passes it. */
internal fun wallZoomBy(
    zoom: Double,
    factor: Double,
): Double {
    val next = wallClampZoom(zoom * factor)
    return if (zoom != 1.0 && minOf(zoom, next) < 1.0 && maxOf(zoom, next) > 1.0) 1.0 else next
}

/** The zoom that shows a wall of [extent] (at 100%) whole in a viewport of [viewportWidth] × [viewportHeight]. */
internal fun wallFitZoom(
    extent: WallRect,
    viewportWidth: Int,
    viewportHeight: Int,
): Double {
    if (extent.width <= 0 || extent.height <= 0 || viewportWidth <= 0 || viewportHeight <= 0) return 1.0
    return wallClampZoom(minOf(viewportWidth.toDouble() / extent.width, viewportHeight.toDouble() / extent.height))
}

/** The zoom a freshly laid out wall starts at: 100% unless less shows it whole, but never below readable. */
internal fun wallInitialZoom(
    extent: WallRect,
    viewportWidth: Int,
    viewportHeight: Int,
): Double = wallFitZoom(extent, viewportWidth, viewportHeight).coerceIn(WALL_MIN_AUTO_ZOOM, 1.0)

/**
 * The view position along one axis that keeps the content under [pointer] (relative to the viewport) in place when the zoom
 * goes [from] → [to]. The zoomed surface starts at [offset] in the view, below or beside unzoomed content such as the label row.
 */
internal fun wallZoomAround(
    viewPosition: Double,
    pointer: Double,
    offset: Double,
    from: Double,
    to: Double,
): Double = offset + (viewPosition + pointer - offset) * (to / from) - pointer

/**
 * Indices of [rects] in reading order: rows top to bottom, a row being the blocks whose tops lie within [tolerance] of its first
 * top, each row left to right. An untouched masonry reads about in its file order.
 */
internal fun wallReadingOrder(
    rects: List<WallRect>,
    tolerance: Int,
): List<Int> {
    val byTop = rects.indices.sortedWith(compareBy({ rects[it].y }, { rects[it].x }))
    val rows = mutableListOf<MutableList<Int>>()
    byTop.forEach { index ->
        val row = rows.lastOrNull()
        if (row != null && rects[index].y - rects[row.first()].y <= tolerance) row += index else rows += mutableListOf(index)
    }
    return rows.flatMap { row -> row.sortedBy { rects[it].x } }
}

/** The block after [current] in [order], or before it when not [forward], wrapping around; the first or last without a current. */
internal fun wallNextBlock(
    order: List<Int>,
    current: Int?,
    forward: Boolean,
): Int? {
    if (order.isEmpty()) return null
    val at = current?.let(order::indexOf)?.takeIf { it >= 0 } ?: return if (forward) order.first() else order.last()
    return order[(at + if (forward) 1 else -1).mod(order.size)]
}

/**
 * The zoom that makes a block [blockWidth] wide (at 100%) readable in a viewport [viewportWidth] wide: its width fitting with
 * [margin] on each side within [[min], [max]], and never less than [current] when that is already readable. A compact block,
 * given with its capped [blockHeight], is fitted whole in [viewportHeight] too.
 */
internal fun wallFocusZoom(
    blockWidth: Int,
    viewportWidth: Int,
    current: Double,
    margin: Int,
    min: Double = 1.0,
    max: Double = 1.5,
    blockHeight: Int? = null,
    viewportHeight: Int = 0,
): Double {
    if (blockWidth <= 0) return maxOf(current, min)
    var fit = (viewportWidth - 2.0 * margin) / blockWidth
    if (blockHeight != null && blockHeight > 0 && viewportHeight > 0) fit = minOf(fit, (viewportHeight - 2.0 * margin) / blockHeight)
    val target = fit.coerceIn(min, max)
    return if (current < min || blockHeight != null) target else maxOf(current, target)
}

/** The share of the viewport's height a compact block takes at most. */
internal const val WALL_COMPACT_SHARE = 1.0

/**
 * The height (at 100%) a compact block is capped at: [share] of a viewport [viewportHeight] pixels high minus top and bottom
 * [WallMetrics.gap] margins at [zoom], rounded down to whole rows below the header, and at least a few rows.
 */
internal fun wallCompactHeight(
    viewportHeight: Int,
    zoom: Double,
    metrics: WallMetrics,
    share: Double = WALL_COMPACT_SHARE,
): Int {
    val chrome = metrics.headerHeight + 2 * metrics.padding
    val usable = (viewportHeight * share - 2 * metrics.gap).coerceAtLeast(0.0)
    val rows = ((usable / zoom - chrome) / metrics.lineHeight).toInt().coerceAtLeast(3)
    return chrome + rows * metrics.lineHeight
}

/**
 * The height (at 100%) a compact block is capped at so that in focused mode every non-expanded card fits within
 * [viewportHeight] at the same focus zoom as shorter cards of width [blockWidth] in [viewportWidth].
 */
internal fun wallFocusCompactHeight(
    blockWidth: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    metrics: WallMetrics,
    share: Double = WALL_COMPACT_SHARE,
): Int {
    val focusZoom =
        if (blockWidth > 0 && viewportWidth > 0) {
            wallFocusZoom(blockWidth, viewportWidth, current = 1.0, margin = metrics.gap)
        } else {
            1.0
        }
    return wallCompactHeight(viewportHeight, focusZoom, metrics, share)
}

/** Whether a block [height] tall (at 100%) opens compact: it exceeds [wallCompactHeight] for [viewportHeight] at [zoom]. */
internal fun wallDefaultCompact(
    height: Int,
    viewportHeight: Int,
    zoom: Double,
    metrics: WallMetrics,
    share: Double = WALL_COMPACT_SHARE,
): Boolean = viewportHeight > 0 && height > wallCompactHeight(viewportHeight, zoom, metrics, share)

/** A compact block's body scroll after moving [offset] by [delta], within the rows its [height] hides under its [cap]. */
internal fun wallBodyScroll(
    offset: Int,
    delta: Int,
    height: Int,
    cap: Int,
): Int = (offset + delta).coerceIn(0, (height - cap).coerceAtLeast(0))

/**
 * [text] broken into rows of at most [columns] characters: at spaces where it can, mid-word for words longer than a row, with
 * line breaks kept. The wall's text is monospace, so characters measure the width.
 */
internal fun wallWrap(
    text: String,
    columns: Int,
): List<String> {
    val width = columns.coerceAtLeast(1)
    val rows = mutableListOf<String>()
    for (paragraph in text.replace("\r\n", "\n").trim().split('\n')) {
        var row = ""
        for (word in paragraph.trim().split(WHITESPACE_RUN).filter { it.isNotEmpty() }) {
            var rest = word
            while (rest.length > width) {
                if (row.isNotEmpty()) {
                    rows += row
                    row = ""
                }
                rows += rest.take(width)
                rest = rest.drop(width)
            }
            row =
                when {
                    row.isEmpty() -> rest
                    row.length + 1 + rest.length <= width -> "$row $rest"
                    else -> {
                        rows += row
                        rest
                    }
                }
        }
        rows += row
    }
    return rows
}

/** The index of the row at [y] (at 100%, from the block's top) in a body scrolled by [offset], or null on the header. */
internal fun wallRowAt(
    y: Double,
    offset: Int,
    metrics: WallMetrics,
): Int? {
    val top = metrics.headerHeight + metrics.padding
    if (y < metrics.headerHeight) return null
    return floor((y - top + offset) / metrics.lineHeight).toInt().takeIf { it >= 0 }
}

/**
 * The view position that shows [rect] (at 100%) at [zoom]: centred horizontally, and vertically too when it fits the viewport,
 * else with its top [margin] below the viewport's top. The zoomed surface starts at ([offsetX], [offsetY]) in the view.
 */
internal fun wallFocusPosition(
    rect: WallRect,
    zoom: Double,
    offsetX: Int,
    offsetY: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    margin: Int,
): Point {
    val width = rect.width * zoom
    val height = rect.height * zoom
    val x = offsetX + rect.x * zoom + width / 2 - viewportWidth / 2.0
    val y =
        if (height + 2 * margin <= viewportHeight) {
            offsetY + rect.y * zoom + height / 2 - viewportHeight / 2.0
        } else {
            offsetY + rect.y * zoom - margin
        }
    return Point(x.roundToInt().coerceAtLeast(0), y.roundToInt().coerceAtLeast(0))
}

/** The most rows a block paints by default; a longer file stays readable on a crowded wall and opens in full elsewhere. */
internal const val WALL_MAX_LINES = 400

/** Default number of file blocks loaded per chunk onto a wall so small/medium scopes load whole without interruption. */
internal const val WALL_LOAD_CHUNK = 60

/** Maximum rows materialized per block across cards and skim modes so huge files or patches never stall the UI thread. */
internal const val WALL_MAX_SKIM_LINES = 2_000

/** Maximum concurrent rich HTML summary panes kept active on a wall before off-screen summaries hibernate to painted rows. */
internal const val WALL_ACTIVE_SUMMARY_LIMIT = 24

/** Selects the initial chunk of up to [limit] paths from [allPaths], plus any [pinned] paths present in [allPaths]. */
internal fun selectInitialWallPaths(
    allPaths: List<String>,
    limit: Int = WALL_LOAD_CHUNK,
    pinned: Set<String> = emptySet(),
): LinkedHashSet<String> {
    val maxInitial = limit.coerceAtLeast(0)
    val initialCount = minOf(maxInitial, allPaths.size)
    val selected = LinkedHashSet<String>(initialCount + pinned.size)
    for (index in 0 until initialCount) selected += allPaths[index]
    if (pinned.isNotEmpty()) {
        for (path in allPaths) {
            if (path in pinned) selected += path
        }
    }
    return selected
}

/** Selects up to [limit] unloaded paths from [allPaths] not yet in [loadedPaths], preserving scope order. */
internal fun selectNextWallPaths(
    allPaths: List<String>,
    loadedPaths: Set<String>,
    limit: Int = WALL_LOAD_CHUNK,
): List<String> {
    val maxAdd = limit.coerceAtLeast(0)
    if (maxAdd == 0) return emptyList()
    val next = ArrayList<String>(minOf(maxAdd, allPaths.size))
    for (path in allPaths) {
        if (path !in loadedPaths) {
            next += path
            if (next.size >= maxAdd) break
        }
    }
    return next
}

internal fun wallLoadMoreAction(
    remaining: Int,
    chunkSize: Int = WALL_LOAD_CHUNK,
): String = if (remaining <= chunkSize) "Load all $remaining" else "Load next $chunkSize"

internal fun wallLoadMoreHeaderText(
    loaded: Int,
    total: Int,
    chunkSize: Int = WALL_LOAD_CHUNK,
): String = "${wallLoadMoreAction((total - loaded).coerceAtLeast(0), chunkSize)} ($loaded / $total)"

internal fun wallMoreCardTitle(
    loaded: Int,
    total: Int,
): String {
    val rem = (total - loaded).coerceAtLeast(0)
    return "+$rem more ${if (rem == 1) "file" else "files"} · $loaded of $total shown"
}

/**
 * Selects up to [limit] paths among [summarizedPaths] to keep rich Markdown panes for, pinning [activePath] and
 * prioritizing cards visible in or nearest to [viewport].
 */
internal fun selectActiveSummaryPaths(
    summarizedPaths: Set<String>,
    rects: Map<String, WallRect>,
    viewport: WallRect?,
    activePath: String?,
    limit: Int = WALL_ACTIVE_SUMMARY_LIMIT,
): Set<String> {
    val maxActive = limit.coerceAtLeast(0)
    if (summarizedPaths.size <= maxActive) return summarizedPaths
    if (maxActive == 0) return emptySet()
    val selected = LinkedHashSet<String>(maxActive)
    if (activePath != null && activePath in summarizedPaths) {
        selected += activePath
        if (selected.size >= maxActive) return selected
    }
    val candidates = summarizedPaths.filter { it !in selected }
    if (viewport == null || viewport.width <= 0 || viewport.height <= 0) {
        for (path in candidates) {
            if (selected.size >= maxActive) break
            selected += path
        }
        return selected
    }
    val vLeft = viewport.x.toLong()
    val vTop = viewport.y.toLong()
    val vRight = vLeft + viewport.width
    val vBottom = vTop + viewport.height
    val cx = viewport.x + viewport.width / 2.0
    val cy = viewport.y + viewport.height / 2.0

    fun intersects(r: WallRect): Boolean =
        r.width > 0 &&
            r.height > 0 &&
            r.x.toLong() < vRight &&
            r.x.toLong() + r.width > vLeft &&
            r.y.toLong() < vBottom &&
            r.y.toLong() + r.height > vTop

    fun distSq(r: WallRect): Double {
        val dx = (r.x + r.width / 2.0) - cx
        val dy = (r.y + r.height / 2.0) - cy
        return dx * dx + dy * dy
    }
    val visible =
        candidates
            .filter { path -> rects[path]?.let(::intersects) == true }
            .sortedBy { path -> rects[path]?.let(::distSq) ?: Double.MAX_VALUE }
    val rest =
        candidates
            .filter { path -> rects[path]?.let(::intersects) != true }
            .sortedBy { path -> rects[path]?.let(::distSq) ?: Double.MAX_VALUE }
    for (path in visible) {
        if (selected.size >= maxActive) break
        selected += path
    }
    for (path in rest) {
        if (selected.size >= maxActive) break
        selected += path
    }
    return selected
}
