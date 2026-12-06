package dev.insight.review.wall

import java.awt.Point
import java.awt.Rectangle

/*
 * Where a wall card's header places its title, stats and switches, as a plain function of the header's text and text widths, so
 * painting and hit-testing read the same rectangles and a card's switches can be clicked before it is first painted.
 */

/** A header switch: which one it is, the word it shows, where the word starts, and the rectangle that takes its clicks. */
internal data class WallHeaderControl(
    val kind: Kind,
    val text: String,
    val textX: Float,
    val bounds: Rectangle,
) {
    enum class Kind { COMPACT, SUMMARY, VIEWED, MENU }
}

/**
 * A laid-out header: the folder starts at [folderX], the file name at [nameX], the stats at [statsX] when there are any, then the
 * left-aligned [controls] and the menu at the right end. [end] is where the left-aligned run stops and [right] the header's right
 * edge (before the menu, when one is placed), so further right-aligned text knows how much room is left.
 */
internal data class WallHeaderLayout(
    val folderX: Float,
    val nameX: Float,
    val statsX: Float?,
    val controls: List<WallHeaderControl>,
    val end: Float,
    val right: Float,
) {
    fun control(kind: WallHeaderControl.Kind): WallHeaderControl? = controls.firstOrNull { it.kind == kind }

    fun bounds(kind: WallHeaderControl.Kind): Rectangle? = control(kind)?.bounds

    fun controlAt(point: Point): WallHeaderControl? = controls.firstOrNull { it.bounds.contains(point) }
}

/**
 * Lays out a header from [pad] to [width] at [top], [height] tall: [title]'s folder and name, [stats], then [controls] in order,
 * each followed by two spaces, and a [menu] word at the right end when it fits after them. Title and stats are measured with
 * [titleWidth], switches with [controlWidth]; each switch's rectangle reaches [slack] past its word on both sides, and the menu's
 * [menuPadding] on both sides.
 */
internal fun wallHeaderLayout(
    title: String,
    stats: String,
    controls: List<Pair<WallHeaderControl.Kind, String>>,
    menu: String?,
    pad: Float,
    width: Float,
    top: Int,
    height: Int,
    titleWidth: (String) -> Float,
    controlWidth: (String) -> Float,
    slack: Int,
    menuPadding: Int,
): WallHeaderLayout {
    val split = title.lastIndexOf('/') + 1
    val folderX = pad
    val nameX = folderX + titleWidth(title.substring(0, split))
    var x = nameX + titleWidth(title.substring(split)) + titleWidth(" ") * 2
    val statsX = if (stats.isNotEmpty()) x.also { x += titleWidth(stats) + titleWidth(" ") * 2 } else null
    val placed = mutableListOf<WallHeaderControl>()
    for ((kind, text) in controls) {
        val w = controlWidth(text)
        placed += WallHeaderControl(kind, text, x, Rectangle(x.toInt() - slack, top, w.toInt() + 2 * slack, height))
        x += w + controlWidth(" ") * 2
    }
    var right = width - pad
    if (menu != null) {
        val menuWidth = controlWidth(menu).toInt() + 2 * menuPadding
        val menuX = right - menuWidth
        if (menuX >= x) {
            placed +=
                WallHeaderControl(WallHeaderControl.Kind.MENU, menu, menuX + menuPadding, Rectangle(menuX.toInt(), top, menuWidth, height))
            right = menuX
        }
    }
    return WallHeaderLayout(folderX, nameX, statsX, placed, x, right)
}
