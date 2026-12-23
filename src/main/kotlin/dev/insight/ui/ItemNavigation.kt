package dev.insight.ui

import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke

/** How a key moves the current item of a chart. */
internal enum class ItemStep { PREVIOUS, NEXT, PAGE_PREVIOUS, PAGE_NEXT, FIRST, LAST }

/**
 * The index after [step] among [count] items, [current] being -1 when none is current. It stops at the ends rather than
 * wrapping, and from no current item Next goes to the first and Previous to the last; -1 when there are no items.
 */
internal fun stepIndex(
    current: Int,
    count: Int,
    step: ItemStep,
    pageSize: Int = 5,
): Int =
    when {
        count <= 0 -> -1
        step == ItemStep.FIRST -> 0
        step == ItemStep.LAST -> count - 1
        current !in 0 until count -> if (step == ItemStep.NEXT || step == ItemStep.PAGE_NEXT) 0 else count - 1
        step == ItemStep.NEXT -> minOf(current + 1, count - 1)
        step == ItemStep.PAGE_NEXT -> minOf(current + pageSize.coerceAtLeast(1), count - 1)
        step == ItemStep.PAGE_PREVIOUS -> maxOf(current - pageSize.coerceAtLeast(1), 0)
        else -> maxOf(current - 1, 0)
    }

/** What a screen reader announces for the current item: the item and its place, or the chart's [overview] when none is current. */
internal fun itemAnnouncement(
    overview: String,
    item: String?,
    index: Int,
    count: Int,
): String = if (item == null || index !in 0 until count) overview else "$item, ${index + 1} of $count. $overview"

/**
 * Lets a custom-drawn chart be operated from the keyboard. The chart is reachable with Tab (a mouse click still does not take
 * focus from the editor); Left and Up move to the previous item, Right and Down to the next, Home and End to the first and
 * last; Enter and Space call [activate] with the current index, which should take the same path as a click on that item.
 * [moveTo] makes an item current (painting its highlight and updating the accessible description). When the chart first gains
 * focus the first item becomes current, so the highlight is visible at once.
 */
internal fun <T : JComponent> T.itemNavigation(
    count: () -> Int,
    current: () -> Int,
    moveTo: (Int) -> Unit,
    activate: (Int) -> Unit,
): T = itemNavigation(count, current, moveTo, { 5 }, activate)

internal fun <T : JComponent> T.itemNavigation(
    count: () -> Int,
    current: () -> Int,
    moveTo: (Int) -> Unit,
    pageSize: () -> Int,
    activate: (Int) -> Unit,
): T =
    apply {
        keyboardReachable()
        markItemFocus()
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (current() !in 0 until count()) stepIndex(-1, count(), ItemStep.FIRST).takeIf { it >= 0 }?.let(moveTo)
                }
            },
        )

        fun bind(
            code: Int,
            key: String,
            action: () -> Unit,
        ) {
            getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(code, 0), key)
            actionMap.put(
                key,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }

        fun step(step: ItemStep) {
            stepIndex(current(), count(), step, pageSize()).takeIf { it >= 0 }?.let(moveTo)
        }

        fun activateCurrent() {
            current().takeIf { it in 0 until count() }?.let(activate)
        }
        bind(KeyEvent.VK_LEFT, "insight.item.previous") { step(ItemStep.PREVIOUS) }
        bind(KeyEvent.VK_UP, "insight.item.previous") { step(ItemStep.PREVIOUS) }
        bind(KeyEvent.VK_RIGHT, "insight.item.next") { step(ItemStep.NEXT) }
        bind(KeyEvent.VK_DOWN, "insight.item.next") { step(ItemStep.NEXT) }
        bind(KeyEvent.VK_PAGE_UP, "insight.item.pagePrevious") { step(ItemStep.PAGE_PREVIOUS) }
        bind(KeyEvent.VK_PAGE_DOWN, "insight.item.pageNext") { step(ItemStep.PAGE_NEXT) }
        bind(KeyEvent.VK_HOME, "insight.item.first") { step(ItemStep.FIRST) }
        bind(KeyEvent.VK_END, "insight.item.last") { step(ItemStep.LAST) }
        bind(KeyEvent.VK_ENTER, "insight.item.activate") { activateCurrent() }
        bind(KeyEvent.VK_SPACE, "insight.item.activate") { activateCurrent() }
    }

/** A click at the centre of [bounds] on this component, for code that takes the event a click on an item would give it. */
internal fun JComponent.syntheticClick(bounds: Rectangle): MouseEvent =
    MouseEvent(
        this,
        MouseEvent.MOUSE_CLICKED,
        System.currentTimeMillis(),
        0,
        bounds.centerX.toInt(),
        bounds.centerY.toInt(),
        1,
        false,
        MouseEvent.BUTTON1,
    )
