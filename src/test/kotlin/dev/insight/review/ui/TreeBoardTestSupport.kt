package dev.insight.review.ui

import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.KeyStroke

/** A mouse event on the board's canvas. */
internal fun TreeBoardPanel.boardEvent(
    id: Int,
    x: Int,
    y: Int,
    button: Int = MouseEvent.NOBUTTON,
    clickCount: Int = if (button == MouseEvent.NOBUTTON) 0 else 1,
    popup: Boolean = false,
    modifiers: Int = 0,
) = MouseEvent(canvas, id, 0, modifiers, x, y, clickCount, popup, button)

internal fun TreeBoardPanel.moveOnBoard(
    x: Int,
    y: Int,
) = canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_MOVED, x, y))

internal fun TreeBoardPanel.moveOnBoard(target: Rectangle) = moveOnBoard(target.centerX.toInt(), target.centerY.toInt())

internal fun TreeBoardPanel.leaveBoard() = canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_EXITED, -10, -10))

/** The tooltip the canvas would show with the pointer at [x], [y]; empty when none. */
internal fun TreeBoardPanel.tooltipAt(
    x: Int,
    y: Int,
): String = canvas.getToolTipText(boardEvent(MouseEvent.MOUSE_MOVED, x, y)).orEmpty()

internal fun TreeBoardPanel.tooltipAt(target: Rectangle): String = tooltipAt(target.centerX.toInt(), target.centerY.toInt())

internal fun TreeBoardPanel.clickOnBoard(
    x: Int,
    y: Int,
    clickCount: Int = 1,
) = canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_CLICKED, x, y, MouseEvent.BUTTON1, clickCount))

internal fun TreeBoardPanel.clickOnBoard(target: Rectangle) = clickOnBoard(target.centerX.toInt(), target.centerY.toInt())

/** Hovers [target] so its row actions show, then clicks it. */
internal fun TreeBoardPanel.clickRowAction(target: Rectangle) {
    moveOnBoard(target)
    clickOnBoard(target)
}

internal fun TreeBoardPanel.rightClickOnBoard(
    x: Int,
    y: Int,
) {
    canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_PRESSED, x, y, MouseEvent.BUTTON3))
    canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_RELEASED, x, y, MouseEvent.BUTTON3, popup = true))
}

internal fun TreeBoardPanel.dragOnBoard(
    fromX: Int,
    fromY: Int,
    toX: Int,
    toY: Int,
) {
    val down = MouseEvent.BUTTON1_DOWN_MASK
    canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_PRESSED, fromX, fromY, MouseEvent.BUTTON1, modifiers = down))
    canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_DRAGGED, toX, toY, MouseEvent.BUTTON1, modifiers = down))
    canvas.dispatchEvent(boardEvent(MouseEvent.MOUSE_RELEASED, toX, toY, MouseEvent.BUTTON1))
}

/** Runs the board's key binding for [keyCode], as a key press within the board would. */
internal fun TreeBoardPanel.pressBoardKey(keyCode: Int) {
    val stroke = KeyStroke.getKeyStroke(keyCode, 0)
    val actionId =
        getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(stroke)
            ?: getInputMap(JComponent.WHEN_FOCUSED).get(stroke)
            ?: error("No binding for $keyCode")
    actionMap.get(actionId).actionPerformed(ActionEvent(this, 0, actionId.toString()))
}

internal fun TreeBoardPanel.paintToImage(
    width: Int,
    height: Int,
) {
    val graphics = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).createGraphics()
    try {
        paint(graphics)
    } finally {
        graphics.dispose()
    }
}

/** What this component paints at its current size. */
internal fun Component.paintedImage(): BufferedImage =
    BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { image ->
        val graphics = image.createGraphics()
        try {
            paint(graphics)
        } finally {
            graphics.dispose()
        }
    }

internal fun Container.layoutAll() {
    doLayout()
    components.filterIsInstance<Container>().forEach { it.layoutAll() }
}
