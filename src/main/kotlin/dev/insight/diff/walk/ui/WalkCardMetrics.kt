package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import dev.insight.review.WrappedSummaryLine
import dev.insight.review.wrapSummaryText
import java.awt.FontMetrics

/** The fonts' measures and the paddings the walkthrough's cards are laid out with, in canvas pixels at 100%. */
internal class WalkCardMetrics(
    val code: FontMetrics,
    val ui: FontMetrics,
    val bold: FontMetrics,
    val small: FontMetrics,
    /** The width of every card; null for the canvas's own, which fits usual code lines. */
    cardWidth: Int? = null,
) {
    val pad = JBUI.scale(8)
    val line = code.height
    val char = maxOf(1, code.charWidth('m'))
    val gutter = char * 10 + JBUI.scale(6)
    val title = ui.height + JBUI.scale(4)
    val place = small.height + JBUI.scale(4)
    val chips = small.height + JBUI.scale(10)
    val width = cardWidth ?: ((pad + gutter + char * 84 + pad) * 6 / 5)

    /** Wrapped lines by text, width and line limit, so painting and measuring don't re-wrap and re-measure each frame. */
    private val wraps = WrapCache<List<String>>()
    private val linkedWraps = WrapCache<List<WrappedSummaryLine>>()

    /** [text] (as plain text when [plain]) wrapped by [walkWrap] in the UI font. */
    fun wrap(
        text: String,
        width: Int,
        maxLines: Int = Int.MAX_VALUE,
        plain: Boolean = false,
    ): List<String> =
        wraps.get(text, width, maxLines, plain) {
            walkWrap(if (plain) walkPlainText(text) else text, width, ui::stringWidth, maxLines)
        }

    /** [text] wrapped by [wrapSummaryText] in the UI font. */
    fun linkedWrap(
        text: String,
        width: Int,
    ): List<WrappedSummaryLine> = linkedWraps.get(text, width, Int.MAX_VALUE, false) { wrapSummaryText(text, width, ui::stringWidth) }
}

/** A small least-recently-used cache of wrapped text, dropped with its [WalkCardMetrics] when fonts change. */
private class WrapCache<V : Any> {
    private data class Key(
        val text: String,
        val width: Int,
        val maxLines: Int,
        val plain: Boolean,
    )

    private val map =
        object : LinkedHashMap<Key, V>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, V>): Boolean = size > WRAP_CACHE_SIZE
        }

    fun get(
        text: String,
        width: Int,
        maxLines: Int,
        plain: Boolean,
        compute: () -> V,
    ): V = map.getOrPut(Key(text, width, maxLines, plain), compute)
}

private const val WRAP_CACHE_SIZE = 512
