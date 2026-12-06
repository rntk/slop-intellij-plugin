package dev.insight.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import java.awt.Component
import javax.swing.DefaultListCellRenderer
import javax.swing.JList
import javax.swing.ListCellRenderer

internal fun <T> labelListCellRenderer(
    nullText: String = "",
    text: (T) -> String?,
): ListCellRenderer<T> =
    if (ApplicationManager.getApplication() != null) {
        textListCellRenderer<T> { value -> if (value == null) nullText else text(value) ?: nullText }
    } else {
        @Suppress("UNCHECKED_CAST")
        (
            object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val rendered = if (value == null) nullText else text(value as T) ?: nullText
                    return super.getListCellRendererComponent(list, rendered, index, isSelected, cellHasFocus)
                }
            } as ListCellRenderer<T>
        )
    }
