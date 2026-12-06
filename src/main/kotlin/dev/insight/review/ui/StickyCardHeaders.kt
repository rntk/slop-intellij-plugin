package dev.insight.review.ui

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Insets
import java.awt.LayoutManager
import javax.swing.JComponent

/** Keeps a card's heading visible while its tall body crosses the viewport, without moving it outside the card. */
internal class StickyCardHeaders {
    private val headings = mutableMapOf<JComponent, Component>()

    /** The last viewport top edge, so a card laid out again between scrolls keeps its heading in view. */
    private var top: Int? = null
    private val reusableInsets = Insets(0, 0, 0, 0)

    /** A card's layout: a [BorderLayout] that re-applies the sticky offset, which a plain layout pass would reset. */
    fun layout(): LayoutManager =
        object : BorderLayout() {
            override fun layoutContainer(parent: Container) {
                super.layoutContainer(parent)
                (parent as? JComponent)?.let(::place)
            }
        }

    /** The [card] must use [layout]. */
    fun add(
        card: JComponent,
        heading: Component,
    ) {
        headings[card] = heading
    }

    fun remove(card: JComponent) {
        headings -= card
    }

    /** [top] is the viewport's top edge in the coordinate system of the cards' parent. */
    fun update(top: Int) {
        if (this.top == top) return
        this.top = top
        for ((card, heading) in headings) place(card, heading)
    }

    private fun place(card: JComponent) {
        val heading = headings[card] ?: return
        place(card, heading)
    }

    private fun place(
        card: JComponent,
        heading: Component,
    ) {
        val top = top ?: return
        val insets = card.getInsets(reusableInsets)
        val start = insets.top
        val end = (card.height - insets.bottom - heading.height).coerceAtLeast(start)
        val y = (top - card.y).coerceIn(start, end)
        if (heading.y != y) {
            heading.setLocation(heading.x, y)
            card.repaint()
        }
    }
}
