package dev.insight.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.util.ui.JBUI
import java.awt.Font
import kotlin.math.roundToInt

/** Returns the IDE editor font (optionally at [size]), falling back to a scaled monospaced font in headless tests. */
internal fun editorCodeFont(
    size: Float? = null,
    fallbackSize: Int = JBUI.scale(12),
): Font =
    try {
        EditorColorsManager.getInstance()?.globalScheme?.let { scheme ->
            scheme.getFont(EditorFontType.PLAIN).deriveFont(size ?: scheme.editorFontSize2D)
        }
    } catch (_: Exception) {
        null
    } ?: Font(Font.MONOSPACED, Font.PLAIN, size?.roundToInt() ?: fallbackSize)
