package dev.insight.ui

import java.awt.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Shared motion helpers and reduced-motion preference for UI transitions.
 *
 * Set `-Dinsight.ui.reducedMotion=true` (or [reducedMotionOverride]) to snap transitions immediately.
 */
internal object UiMotion {
    private const val REDUCED_MOTION_PROPERTY = "insight.ui.reducedMotion"

    @Volatile
    var reducedMotionOverride: Boolean? = null

    fun isReducedMotionEnabled(): Boolean =
        reducedMotionOverride ?: java.lang.Boolean.getBoolean(REDUCED_MOTION_PROPERTY)

    fun easeOutCubic(progress: Double): Double {
        val t = progress.coerceIn(0.0, 1.0)
        return 1.0 - (1.0 - t).pow(3.0)
    }

    fun easeInOutCubic(progress: Double): Double {
        val t = progress.coerceIn(0.0, 1.0)
        return if (t < 0.5) 4.0 * t * t * t else 1.0 - (-2.0 * t + 2.0).pow(3.0) / 2.0
    }

    fun lerpColor(
        from: Color,
        to: Color,
        progress: Float,
    ): Color {
        val t = progress.coerceIn(0f, 1f)
        if (t <= 0f) return from
        if (t >= 1f) return to
        return Color(
            (from.red + (to.red - from.red) * t).roundToInt().coerceIn(0, 255),
            (from.green + (to.green - from.green) * t).roundToInt().coerceIn(0, 255),
            (from.blue + (to.blue - from.blue) * t).roundToInt().coerceIn(0, 255),
            (from.alpha + (to.alpha - from.alpha) * t).roundToInt().coerceIn(0, 255),
        )
    }
}
