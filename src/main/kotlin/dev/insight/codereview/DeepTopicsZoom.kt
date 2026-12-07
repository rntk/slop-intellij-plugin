package dev.insight.codereview

internal enum class DeepTopicsKey { UP, DOWN, LEFT, RIGHT, PAGE_UP, PAGE_DOWN, HOME, END }

internal object DeepTopicsZoom {
    const val MIN = 0.25
    const val MAX = 3.0
    const val STEP = 1.2

    /** Focusing a topic or code block zooms in to at least 100%, so text is readable where it lands. */
    const val FOCUS = 1.0

    fun clamp(zoom: Double): Double = zoom.coerceIn(MIN, MAX)
}
