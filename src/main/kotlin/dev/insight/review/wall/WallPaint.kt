package dev.insight.review.wall

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D

/** The fonts and colours the wall's cards and controls share, read from the editor's scheme each time so a scheme change shows. */
internal object WallPaint {
    /** Below this size text is drawn as its shape. */
    const val SKETCH_FONT_SIZE = 4.5f
    const val CARD_HEADER_QUIET_SCALE = 0.9f
    private const val HEADER_CONTROL_FONT_SCALE = 1.38f
    private const val CARD_HEADER_SCALE = 0.92f
    private const val CARD_HEADER_CONTROL_SCALE = CARD_HEADER_QUIET_SCALE * 1.2f
    val ADDED = JBColor(0xDDF5E3, 0x2D4535)
    val REMOVED = JBColor(0xF9DEDE, 0x4D3134)

    fun scheme(): EditorColorsScheme = EditorColorsManager.getInstance().globalScheme

    fun textFont(): Font = scheme().let { it.getFont(EditorFontType.PLAIN).deriveFont(it.editorFontSize2D) }

    fun headerFont(): Font = textFont().let { it.deriveFont(it.size2D * CARD_HEADER_SCALE) }

    fun cardHeaderControlFont(): Font = headerFont().let { it.deriveFont(it.size2D * CARD_HEADER_CONTROL_SCALE) }

    fun headerControlFont(): Font = JBFont.small().let { it.deriveFont(it.size2D * HEADER_CONTROL_FONT_SCALE) }

    fun applyOpacity(
        g: Graphics2D,
        opacity: Double,
    ) {
        if (opacity >= 1.0) return
        val inherited = (g.composite as? AlphaComposite)?.alpha ?: 1f
        g.composite = AlphaComposite.SrcOver.derive(inherited * opacity.toFloat())
    }

    /** The scheme's diff colour softened toward the background, so dozens of tinted blocks stay calm. */
    fun tint(
        scheme: EditorColorsScheme,
        key: TextAttributesKey,
        fallback: Color,
        background: Color,
    ): Color = ColorUtil.mix(background, scheme.getAttributes(key)?.backgroundColor ?: fallback, 0.7)
}
