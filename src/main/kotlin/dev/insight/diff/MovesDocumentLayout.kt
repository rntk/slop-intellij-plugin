package dev.insight.diff

import dev.insight.review.ui.DocumentCamera
import dev.insight.review.ui.DocumentCameras
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/** The two documents of the moves view: the file the code left, and the files it went to. */
internal enum class MoveSide {
    SOURCE,
    TARGET,
    ;

    val other: MoveSide get() = if (this == SOURCE) TARGET else SOURCE
}

/** A vertical stretch, in document or screen pixels. */
internal data class MoveSpan(
    val top: Double,
    val bottom: Double,
) {
    val height: Double get() = bottom - top
    val middle: Double get() = (top + bottom) / 2

    fun toScreen(camera: DocumentCamera) = MoveSpan((top - camera.y) * camera.zoom, (bottom - camera.y) * camera.zoom)

    /** This stretch, grown around its middle to at least [height]. */
    fun atLeast(height: Double): MoveSpan = if (this.height >= height) this else MoveSpan(middle - height / 2, middle + height / 2)
}

/**
 * The cameras of both documents, which always share their zoom. While the documents scroll together, a y here may lie
 * outside its document: the document then shows its nearest end, and the difference between both ys, which is what keeps
 * moved code side by side, survives until scrolling comes back. [MovesScrolling.shown] gives the cameras to show.
 */
internal data class MovesCameras(
    val source: DocumentCamera,
    val target: DocumentCamera,
) {
    val zoom: Double get() = source.zoom

    operator fun get(side: MoveSide): DocumentCamera = if (side == MoveSide.SOURCE) source else target

    fun with(
        side: MoveSide,
        camera: DocumentCamera,
    ): MovesCameras = if (side == MoveSide.SOURCE) copy(source = camera) else copy(target = camera)

    fun map(change: (MoveSide, DocumentCamera) -> DocumentCamera) =
        MovesCameras(change(MoveSide.SOURCE, source), change(MoveSide.TARGET, target))
}

/** Scrolling and zooming two documents in step. `last` is how far down each document's camera can go, in document pixels. */
internal object MovesScrolling {
    fun shown(
        cameras: MovesCameras,
        last: (MoveSide) -> Double,
    ): MovesCameras = cameras.map { side, camera -> camera.copy(y = camera.y.coerceIn(0.0, maxOf(0.0, last(side)))) }

    /** Keeps [cameras] where at least one document still moves; documents that scroll on their own stay inside themselves. */
    fun limit(
        cameras: MovesCameras,
        together: Boolean,
        last: (MoveSide) -> Double,
    ): MovesCameras {
        if (!together) return shown(cameras, last)
        val below = MoveSide.entries.minOf { cameras[it].y - maxOf(0.0, last(it)) }
        val above = MoveSide.entries.maxOf { cameras[it].y }
        return when {
            below > 0 -> shift(cameras, -below)
            above < 0 -> shift(cameras, -above)
            else -> cameras
        }
    }

    /** Scrolls [side] by [dy] document pixels, and the other document with it when [together]. */
    fun scroll(
        cameras: MovesCameras,
        side: MoveSide,
        dy: Double,
        together: Boolean,
        last: (MoveSide) -> Double,
    ): MovesCameras {
        val moved = if (together) shift(cameras, dy) else cameras.with(side, cameras[side].let { it.copy(y = it.y + dy) })
        return limit(moved, together, last)
    }

    /** Zooms both documents to [zoom], each keeping what is at screen point ([x], [y]) in place. */
    fun zoom(
        cameras: MovesCameras,
        x: Double,
        y: Double,
        zoom: Double,
    ): MovesCameras {
        val gain = 1 / cameras.zoom - 1 / zoom
        return cameras.map { _, camera -> DocumentCamera(zoom, camera.x + x * gain, camera.y + y * gain) }
    }

    private fun shift(
        cameras: MovesCameras,
        dy: Double,
    ) = cameras.map { _, camera -> camera.copy(y = camera.y + dy) }
}

/** Bringing the two ends of a move to the same height on screen. */
internal object MovesAlignment {
    /**
     * [cameras] at [zoom] with the document positions [source] and [target] at one screen y: [preferred], or higher where a
     * document's top cannot come down that far. Exact as long as both documents have blank room below them.
     */
    fun align(
        cameras: MovesCameras,
        source: Double,
        target: Double,
        preferred: Double,
        zoom: Double,
    ): MovesCameras {
        val y = minOf(preferred, source * zoom, target * zoom)
        return MovesCameras(
            DocumentCamera(zoom, alignedX(cameras.source, zoom), source - y / zoom),
            DocumentCamera(zoom, alignedX(cameras.target, zoom), target - y / zoom),
        )
    }

    /** Code read after zooming in starts at its line numbers; without zooming, sideways scrolling is kept. */
    fun alignedX(
        camera: DocumentCamera,
        zoom: Double,
    ): Double = if (abs(zoom / camera.zoom - 1) < EPSILON) camera.x else 0.0

    /**
     * Where the first row of a move should land so that what the reader looks at barely moves: a row now at [row] keeps its
     * place as if the document were zoomed by [growth] around [pointer], within [lowest]..[highest].
     */
    fun preferredY(
        row: Double?,
        pointer: Double?,
        growth: Double,
        lowest: Double,
        highest: Double,
    ): Double {
        val top = maxOf(lowest, highest)
        if (row == null) return (lowest + (top - lowest) * FAR_FRACTION)
        val still = pointer ?: row
        return (still - (still - row) * growth).coerceIn(lowest, top)
    }

    fun isAligned(
        cameras: MovesCameras,
        source: Double,
        target: Double,
    ): Boolean = abs((source - cameras.source.y) - (target - cameras.target.y)) * cameras.zoom < ALIGNED_WITHIN

    private const val EPSILON = 1e-6
    private const val ALIGNED_WITHIN = 0.5
    private const val FAR_FRACTION = 0.25
}

/** Both cameras flying in step: they share zoom and progress in every frame, and end exactly at [to]. */
internal class MovesFlight(
    val from: MovesCameras,
    val to: MovesCameras,
    private val width: Double,
    private val height: Double,
) {
    private val zoomed = abs(to.zoom / from.zoom - 1) > 1e-6

    /** The longer of both ways, in viewport heights. */
    private val distance =
        MoveSide.entries.maxOf { abs(to[it].y - from[it].y) * minOf(from.zoom, to.zoom) / height.coerceAtLeast(1.0) }

    /** How far a long flight at one zoom zooms out on the way, so the way can be seen. */
    private val dip = if (zoomed || distance <= NEAR) 0.0 else (MAX_DIP * (1 - NEAR / distance))

    val durationMs: Double = (DocumentCameras.ZOOM_MS + distance * MS_PER_VIEWPORT).coerceAtMost(MAX_MS)

    fun at(progress: Double): MovesCameras {
        if (progress <= 0) return from
        if (progress >= 1) return to
        if (zoomed) {
            val zoom = from.zoom * (to.zoom / from.zoom).pow(DocumentCameras.easeOut(progress))
            // Linear in 1/zoom, so what holds still between both ends holds still on the way.
            val done = (1 / zoom - 1 / from.zoom) / (1 / to.zoom - 1 / from.zoom)
            return from.map { side, camera -> between(camera, to[side], done).copy(zoom = zoom) }
        }
        val done = if (dip > 0) DocumentCameras.easeInOut(progress) else DocumentCameras.easeOut(progress)
        val zoom = from.zoom * (1 - dip * sin(PI * done).pow(2))
        val gain = 1 / from.zoom - 1 / zoom
        return from.map { side, camera ->
            val at = between(camera, to[side], done)
            DocumentCamera(zoom, at.x + width / 2 * gain, at.y + height / 2 * gain)
        }
    }

    private fun between(
        a: DocumentCamera,
        b: DocumentCamera,
        t: Double,
    ) = DocumentCamera(a.zoom, a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)

    private companion object {
        const val NEAR = 1.5
        const val MAX_DIP = 0.6
        const val MS_PER_VIEWPORT = 60.0
        const val MAX_MS = 650.0
    }
}

/** The screen edge an end of a move lies beyond. */
internal enum class MoveEdge { ABOVE, BELOW }

/** One end of a move on screen; [edge] is null while any of it can be seen between the sticky header and the bottom. */
internal data class MoveEnd(
    val span: MoveSpan,
    val edge: MoveEdge?,
) {
    companion object {
        fun of(
            span: MoveSpan,
            top: Double,
            bottom: Double,
        ): MoveEnd =
            MoveEnd(
                span,
                when {
                    span.bottom <= top + 1 -> MoveEdge.ABOVE
                    span.top >= bottom - 1 -> MoveEdge.BELOW
                    else -> null
                },
            )
    }
}

/** An off-screen end that wants a chip: how far off it is, and the screen y of the move's other end. */
internal data class ChipRequest(
    val block: Int,
    val side: MoveSide,
    val edge: MoveEdge,
    val distance: Double,
    val otherY: Double,
    /** Kept out of a collapsed chip, as for the selected move. */
    val pinned: Boolean = false,
)

/** A chip on [side] at [edge], [row] rows away from it, standing for one move or for several that found no room. */
internal data class MovesChip(
    val blocks: List<Int>,
    val side: MoveSide,
    val edge: MoveEdge,
    val row: Int,
) {
    val collapsed: Boolean get() = blocks.size > 1
}

internal object MovesChips {
    /**
     * Chips for [requests], at most [limit] per side and edge: the nearest ends keep their own, ordered as their other ends
     * so their ribbons don't cross, and the rest share one at the very edge. A source chip and a target chip share a row
     * when [fits] says both have room there.
     */
    fun stack(
        requests: List<ChipRequest>,
        limit: Int = LIMIT,
        fits: (source: List<Int>, target: List<Int>) -> Boolean = { _, _ -> false },
    ): List<MovesChip> =
        MoveEdge.entries.flatMap { edge ->
            val columns = MoveSide.entries.map { side -> column(requests.filter { it.side == side && it.edge == edge }, limit, edge) }
            var row = 0
            (0 until maxOf(columns[0].size, columns[1].size)).flatMap { index ->
                val source = columns[0].getOrNull(index)
                val target = columns[1].getOrNull(index)
                val shared = source != null && target != null && fits(source, target)
                listOfNotNull(
                    source?.let { MovesChip(it, MoveSide.SOURCE, edge, row).also { if (!shared) row++ } },
                    target?.let { MovesChip(it, MoveSide.TARGET, edge, row).also { row++ } },
                )
            }
        }

    /** The groups of one side and edge, from the edge inwards. */
    private fun column(
        requests: List<ChipRequest>,
        limit: Int,
        edge: MoveEdge,
    ): List<List<Int>> {
        val byImportance = requests.sortedWith(compareByDescending<ChipRequest> { it.pinned }.thenBy { it.distance })
        val single = if (requests.size <= limit) byImportance else byImportance.take(limit - 1)
        val rest = byImportance.drop(single.size).map { it.block }.sorted()
        val ordered = single.sortedBy { it.otherY }.map { listOf(it.block) }
        return listOfNotNull(rest.takeIf { it.isNotEmpty() }) + if (edge == MoveEdge.ABOVE) ordered else ordered.reversed()
    }

    const val LIMIT = 3
}

/** The curved band between the [source] and [target] stretches across a gutter; [clamped] when an end is off screen. */
internal class MovesRibbon(
    val block: Int,
    val source: MoveSpan,
    val target: MoveSpan,
    val clamped: Boolean,
) {
    fun path(width: Double): Path2D.Double =
        Path2D.Double().apply {
            moveTo(0.0, source.top)
            curveTo(width / 2, source.top, width / 2, target.top, width, target.top)
            lineTo(width, target.bottom)
            curveTo(width / 2, target.bottom, width / 2, source.bottom, 0.0, source.bottom)
            closePath()
        }

    /** The ribbon's upper and lower edge, without the ends where it meets the rows. */
    fun edges(width: Double): Path2D.Double =
        Path2D.Double().apply {
            moveTo(0.0, source.top)
            curveTo(width / 2, source.top, width / 2, target.top, width, target.top)
            moveTo(0.0, source.bottom)
            curveTo(width / 2, source.bottom, width / 2, target.bottom, width, target.bottom)
        }

    /** The stretch the ribbon covers at [x] of a gutter [width] wide. */
    fun at(
        x: Double,
        width: Double,
    ): MoveSpan {
        val goal = (x / width.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
        var low = 0.0
        var high = 1.0
        repeat(BISECTIONS) {
            val t = (low + high) / 2
            if (1.5 * t * (1 - t) + t * t * t < goal) low = t else high = t
        }
        val t = (low + high) / 2
        val s = t * t * (3 - 2 * t)
        return MoveSpan(source.top + (target.top - source.top) * s, source.bottom + (target.bottom - source.bottom) * s)
    }

    companion object {
        private const val BISECTIONS = 20

        /** The ribbon under ([x], [y]) within [slack] pixels; the thinnest one, as it is the hardest to point at. */
        fun hit(
            ribbons: List<MovesRibbon>,
            x: Double,
            y: Double,
            width: Double,
            slack: Double,
        ): MovesRibbon? =
            ribbons
                .map { it to it.at(x, width) }
                .filter { (_, span) -> y >= span.top - slack && y <= span.bottom + slack }
                .minByOrNull { (_, span) -> span.height }
                ?.first
    }
}

internal object MovesColors {
    /**
     * A color index below [colors] for each move, given which moves follow each other in the two documents: cycling through
     * the colors, but never the same for neighbors on either side. Needs five colors, as a move has four neighbors at most.
     */
    fun assign(
        source: List<Int>,
        target: List<Int>,
        colors: Int,
    ): Map<Int, Int> {
        val neighbors = HashMap<Int, MutableSet<Int>>()
        for (order in listOf(source, target)) {
            order.zipWithNext { a, b ->
                neighbors.getOrPut(a) { mutableSetOf() } += b
                neighbors.getOrPut(b) { mutableSetOf() } += a
            }
        }
        val assigned = LinkedHashMap<Int, Int>()
        for ((position, move) in source.withIndex()) {
            val taken = neighbors[move].orEmpty().mapNotNullTo(HashSet()) { assigned[it] }
            assigned[move] = (0 until colors).map { (position + it) % colors }.firstOrNull { it !in taken } ?: (position % colors)
        }
        return assigned
    }
}

/** The rows of a unified patch that show one side of a moved block, split into the matched ones and the context between them. */
internal class MoveRows(
    val matched: List<IntRange>,
    val context: List<IntRange>,
) {
    val first: Int? get() = (matched + context).minOfOrNull { it.first }
    val last: Int? get() = (matched + context).maxOfOrNull { it.last }

    companion object {
        /** The rows of [lines] by [rowOf], which gives the one-based patch row of a line, or null outside the hunks. */
        fun of(
            lines: IntRange,
            matches: Set<Int>,
            rowOf: (Int) -> Int?,
        ): MoveRows {
            val (matched, context) = lines.mapNotNull { line -> rowOf(line)?.let { line to it } }.partition { it.first in matches }
            return MoveRows(runs(matched.map { it.second }), runs(context.map { it.second }))
        }

        internal fun runs(rows: List<Int>): List<IntRange> {
            val runs = mutableListOf<IntRange>()
            for (row in rows) {
                val last = runs.lastOrNull()
                if (last != null && row == last.last + 1) runs[runs.lastIndex] = last.first..row else runs += row..row
            }
            return runs
        }
    }
}

/** A file header on screen: at the top of its [section], sticking to the top of the view while the section is scrolled through. */
internal fun stickyHeader(
    section: Rectangle2D,
    viewWidth: Double,
    viewHeight: Double,
    headerHeight: Double,
): Rectangle2D.Double? {
    if (section.y > viewHeight || section.maxY < 0) return null
    // A header never covers more than its own section.
    val height = minOf(headerHeight, section.height)
    val top = section.y.coerceAtLeast(0.0).coerceAtMost(section.maxY - height)
    // Scrolled sideways, the header stays in view; over a much narrower section, it uses the room beside it.
    val left = section.x.coerceIn(0.0, maxOf(0.0, viewWidth))
    val right = if (section.maxX - left < viewWidth * NARROW_SECTION) viewWidth else minOf(section.maxX, viewWidth)
    return Rectangle2D.Double(left, top, (right - left).coerceAtLeast(0.0), height)
}

/** A section narrower than this share of the view leaves too little room for its header. */
private const val NARROW_SECTION = 0.6
