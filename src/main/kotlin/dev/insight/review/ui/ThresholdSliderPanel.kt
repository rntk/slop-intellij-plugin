package dev.insight.review.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSlider

/**
 * A threshold [slider] with a slim score histogram above it, so the reader sees how many results sit behind each
 * value. Bars from the threshold up are accented; hovering shows how many results the current threshold keeps.
 */
internal class ThresholdSliderPanel(
    val slider: JSlider,
    barHeight: Int = 16,
) : JPanel(BorderLayout()) {
    private var scores: List<Double> = emptyList()
    internal val currentScores: List<Double> get() = scores
    private var counts = IntArray(SCORE_HISTOGRAM_BINS)
    private val histogram =
        object : JComponent() {
            init {
                preferredSize = Dimension(0, JBUI.scale(barHeight))
                toolTipText = ""
            }

            override fun getToolTipText(event: MouseEvent): String? {
                if (scores.isEmpty()) return null
                val bin = binAt(event.x)
                val low = bin * 100 / SCORE_HISTOGRAM_BINS
                val high = (bin + 1) * 100 / SCORE_HISTOGRAM_BINS
                return "${counts[bin]} in $low–$high% · ${countAtLeast(scores, slider.value)} of ${scores.size} at ≥ ${slider.value}%"
            }

            override fun paintComponent(g: Graphics) {
                val max = counts.max()
                if (max == 0) return
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val left = trackLeft()
                    val width = (this.width - 2 * left).coerceAtLeast(SCORE_HISTOGRAM_BINS)
                    val gap = JBUI.scale(1)
                    for (bin in counts.indices) {
                        val h = histogramBarHeight(counts[bin], max, this.height - 1)
                        if (h == 0) continue
                        val x0 = left + width * bin / SCORE_HISTOGRAM_BINS
                        val x1 = left + width * (bin + 1) / SCORE_HISTOGRAM_BINS
                        g2.color = if (binReachesThreshold(bin, SCORE_HISTOGRAM_BINS, slider.value)) ACCENT else MUTED
                        g2.fillRect(x0 + gap / 2, this.height - h, (x1 - x0 - gap).coerceAtLeast(1), h)
                    }
                } finally {
                    g2.dispose()
                }
            }

            private fun binAt(x: Int): Int {
                val left = trackLeft()
                val width = (this.width - 2 * left).coerceAtLeast(1)
                return ((x - left) * SCORE_HISTOGRAM_BINS / width).coerceIn(0, SCORE_HISTOGRAM_BINS - 1)
            }
        }

    init {
        name = slider.name?.let { "$it-panel" }
        isOpaque = false
        slider.isOpaque = false
        add(histogram, BorderLayout.NORTH)
        add(slider, BorderLayout.CENTER)
        slider.addChangeListener { histogram.repaint() }
    }

    /** Replaces the scores the histogram counts; an empty list hides the bars. */
    fun setScores(values: Collection<Double>) {
        scores = values.toList()
        counts = scoreHistogram(scores)
        histogram.repaint()
    }

    /** Half the slider thumb: the track starts this far in, so bars line up with the values under them. */
    private fun trackLeft(): Int = JBUI.scale(7)

    private companion object {
        val ACCENT = JBColor(0x3574F0, 0x548AF7)
        val MUTED = JBColor(0xC9CCD6, 0x4E5157)
    }
}
