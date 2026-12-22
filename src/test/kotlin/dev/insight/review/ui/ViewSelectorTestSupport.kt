package dev.insight.review.ui

import java.awt.Component
import javax.swing.JComboBox

/** Picks an entry of the Topics view drop-down by enum name, as a reader would. */
internal fun selectTopicsMode(
    components: List<Component>,
    mode: String,
) {
    val combo = components.filterIsInstance<JComboBox<*>>().single { it.name == "topics-mode" }
    combo.selectedItem = (0 until combo.itemCount).map { combo.getItemAt(it) as Enum<*> }.single { it.name.equals(mode, ignoreCase = true) }
}
