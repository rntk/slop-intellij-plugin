package dev.insight.review.wall

import java.awt.Dimension
import java.awt.Point
import kotlin.math.roundToInt

/**
 * Where a wall's cards sit at 100%, by path, and what may still move them: until the reader arranges the cards, each change of the
 * room or of a card's size asks for another pack.
 */
internal class WallCardLayout {
    private val positions = mutableMapOf<String, Point>()
    private val bounds = mutableMapOf<String, WallRect>()

    /** Set once the reader moves a block: the layout is theirs and viewport changes no longer repack it. */
    var arranged = false
        private set

    /** Card width locked once blocks are arranged so newly added wider cards never overlap existing columns. */
    private var lockedWidth: Int? = null

    /** Keep the overview's slots during filtering, until another layout operation needs to reflow it. */
    private var heldWidth: Int? = null

    /** The room the blocks were last packed for; null asks for a pack. */
    private var packedFor: Dimension? = null

    /** The cached bounds recorded during layout, by path. */
    val rects: Map<String, WallRect> get() = bounds

    val isEmpty: Boolean get() = positions.isEmpty()

    /** Whether the cards keep their slots, so a joining card is placed around them. */
    val keepsSlots: Boolean get() = arranged || heldWidth != null

    /** The width every card must have to fit its slot, if any. */
    val cardWidth: Int? get() = lockedWidth ?: heldWidth

    operator fun contains(path: String): Boolean = path in positions

    fun position(path: String): Point? = positions[path]

    fun clear() {
        positions.clear()
        bounds.clear()
        arranged = false
        lockedWidth = null
        heldWidth = null
    }

    fun retain(paths: Set<String>) {
        positions.keys.retainAll(paths)
        bounds.keys.retainAll(paths)
    }

    /** Asks for a pack. */
    fun invalidate() {
        packedFor = null
    }

    /** Whether the cards must be packed for [room]; they count as packed for it from now on. */
    fun beginPack(room: Dimension): Boolean {
        if (room == packedFor) return false
        packedFor = room
        return true
    }

    fun place(
        path: String,
        rect: WallRect,
    ) {
        positions[path] = Point(rect.x, rect.y)
        bounds[path] = rect
    }

    /** Records the bounds of a card that changed its size in its place. */
    fun measure(
        path: String,
        rect: WallRect,
    ) {
        bounds[path] = rect
    }

    /** Moves the card at [path], of [size], to where the reader dragged it. */
    fun move(
        path: String,
        at: Point,
        size: Dimension,
    ) {
        positions[path] = at
        bounds[path] = bounds[path]?.copy(x = at.x, y = at.y) ?: WallRect(at.x, at.y, size.width, size.height)
        // A moved block is the reader's layout; a later viewport size must not repack it.
        arranged = true
    }

    /** Keeps the slots of cards [width] wide while a filter takes files away and brings them back. */
    fun hold(width: Int) {
        heldWidth = width
    }

    /** Ends [hold]; unless the reader arranged the cards, only those of [visible] files keep their place until the next pack. */
    fun release(visible: () -> Set<String>) {
        if (heldWidth == null) return
        heldWidth = null
        if (arranged) return
        retain(visible())
        packedFor = null
    }

    /** Fixes the slots of cards [width] wide as if the reader had arranged them; the result undoes that. */
    fun freeze(width: Int): () -> Unit {
        val previousLocked = lockedWidth
        val previousHeld = heldWidth
        arranged = true
        lockedWidth = width
        heldWidth = null
        return {
            arranged = false
            lockedWidth = previousLocked
            heldWidth = previousHeld
        }
    }

    /**
     * Packs the cards at [paths], [width] wide and of [heights], into columns that suit [room]. With [keepColumns] each stays in
     * its column and only makes way for the cards above it that changed their height.
     */
    fun pack(
        paths: List<String>,
        heights: List<Int>,
        width: Int,
        room: Dimension,
        gap: Int,
        keepColumns: Boolean,
    ) {
        val rects =
            if (keepColumns) {
                val previousBottoms = mutableMapOf<Int, Int>()
                val nextBottoms = mutableMapOf<Int, Int>()
                paths.zip(heights).map { (path, height) ->
                    val at = positions.getValue(path)
                    val x = at.x
                    val y = at.y + (nextBottoms[x] ?: 0) - (previousBottoms[x] ?: 0)
                    previousBottoms[x] = at.y + (bounds[path]?.height ?: height)
                    nextBottoms[x] = y + height
                    WallRect(x, y, width, height)
                }
            } else {
                wallLayout(heights, width, wallColumns(heights, width, gap, room.width, room.height), gap)
            }
        bounds.clear()
        paths.zip(rects).forEach { (path, rect) -> place(path, rect) }
    }

    /** Stacks the cards at [paths], [width] wide and of [heights], in one column; a card [shown] in part leaves less of its gap. */
    fun stack(
        paths: List<String>,
        heights: List<Int>,
        width: Int,
        gap: Int,
        shown: (path: String) -> Double,
    ) {
        var top = gap
        paths.zip(heights).forEach { (path, height) ->
            place(path, WallRect(gap, top, width, height))
            top += height + (gap * shown(path)).roundToInt()
        }
    }

    /** What the other mode finds again when the reader comes back to it. */
    fun save(): Saved = Saved(arranged, lockedWidth, positions.toMap(), bounds.toMap())

    /** Takes back [saved], or starts without any places. */
    fun restore(saved: Saved?) {
        positions.clear()
        bounds.clear()
        saved?.let {
            positions.putAll(it.positions)
            bounds.putAll(it.bounds)
        }
        arranged = saved?.arranged ?: false
        lockedWidth = saved?.lockedWidth
    }

    class Saved(
        val arranged: Boolean,
        val lockedWidth: Int?,
        val positions: Map<String, Point>,
        val bounds: Map<String, WallRect>,
    )
}
