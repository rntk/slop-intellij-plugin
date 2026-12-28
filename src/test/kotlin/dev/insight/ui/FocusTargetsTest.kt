package dev.insight.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Component
import java.awt.DefaultKeyboardFocusManager
import java.awt.KeyboardFocusManager
import java.awt.event.FocusEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTree

class FocusTargetsTest {
    private val requested = mutableListOf<Component>()

    private inner class Item(
        id: String,
    ) : JPanel(BorderLayout()) {
        init {
            name = id
            isFocusable = true
        }

        override fun requestFocusInWindow(): Boolean {
            requested += this
            return true
        }
    }

    private fun withOwner(
        owner: Component?,
        run: () -> Unit,
    ) {
        val previous = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        KeyboardFocusManager.setCurrentKeyboardFocusManager(
            object : DefaultKeyboardFocusManager() {
                override fun getFocusOwner() = owner
            },
        )
        try {
            run()
        } finally {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(previous)
        }
    }

    private fun page(vararg parts: Component) = JPanel().apply { parts.forEach(::add) }

    @Test
    fun testDeclaredItemComesBeforeOtherTargets() {
        val item = Item("first")
        val view = Item("view").apply { firstFocus { item }.add(item) }
        assertSame(item, page(JTree(), view).firstItem())
    }

    @Test
    fun testHiddenAndDetachedItemsAreSkipped() {
        val hidden = Item("hidden").apply { firstFocus { this }.isVisible = false }
        val detached = Item("detached")
        val view = JPanel().firstFocus { detached }
        assertNull(page(hidden, view).firstItem())
        val tree = JTree()
        assertSame(tree, page(hidden, view, tree).firstItem())
    }

    @Test
    fun testViewWithoutItemsFallsBackToItsScrollPane() {
        val scroll = JScrollPane(JPanel())
        assertNull(page(scroll).firstItem())
        assertSame(scroll, page(scroll).focusTarget())
    }

    @Test
    fun testRemovedOwnerHandsFocusToItsReplacement() {
        val old = Item("row:b")
        val host = page(Item("row:a").firstFocusSelf(), old)
        val replacement = Item("row:b")
        withOwner(old) {
            keepFocusWithin(host) {
                host.removeAll()
                host.add(Item("row:a").firstFocusSelf())
                host.add(replacement)
            }
        }
        assertEquals(listOf<Component>(replacement), requested)
    }

    @Test
    fun testRemovedOwnerWithoutReplacementHandsFocusToTheFirstItem() {
        val old = Item("row:b")
        val host = page(old)
        val first = Item("row:a").firstFocusSelf()
        withOwner(old) {
            keepFocusWithin(host) {
                host.removeAll()
                host.add(first)
            }
        }
        assertEquals(listOf<Component>(first), requested)
    }

    @Test
    fun testReattachedOwnerKeepsFocus() {
        val owner = Item("wall")
        val host = page(Item("row:a").firstFocusSelf(), owner)
        withOwner(owner) {
            keepFocusWithin(host) {
                host.remove(owner)
                host.add(owner)
            }
        }
        assertEquals(listOf<Component>(owner), requested)
    }

    @Test
    fun testEmptiedHostTakesFocusItself() {
        val owner = Item("only")
        val host = Item("host").apply { add(owner) }
        withOwner(owner) { keepFocusWithin(host) { host.removeAll() } }
        assertEquals(listOf<Component>(host), requested)
    }

    @Test
    fun testFocusWaitingOnAnEmptyPageMovesToTheFirstItem() {
        val host = page()
        val first = Item("row:a").firstFocusSelf()
        withOwner(host) { keepFocusWithin(host) { host.add(first) } }
        assertEquals(listOf<Component>(first), requested)
    }

    @Test
    fun testFocusElsewhereOrUndisturbedIsLeftAlone() {
        val owner = Item("owner")
        val sibling = Item("sibling").firstFocusSelf()
        val host = page(owner, sibling)
        withOwner(owner) { keepFocusWithin(host) { host.remove(sibling) } }
        for (outside in listOf(Item("editor"), null)) {
            withOwner(outside) { keepFocusWithin(host) { host.removeAll() } }
        }
        assertEquals(emptyList<Component>(), requested)
    }

    @Test
    fun testContainerPassesFocusOnExceptWhenMovingBackwards() {
        val first = Item("row:a").firstFocusSelf()
        val host = page(first).passFocusToFirstItem()

        fun gain(cause: FocusEvent.Cause) =
            host.focusListeners.forEach { it.focusGained(FocusEvent(host, FocusEvent.FOCUS_GAINED, false, null, cause)) }
        gain(FocusEvent.Cause.TRAVERSAL_BACKWARD)
        assertEquals(emptyList<Component>(), requested)
        gain(FocusEvent.Cause.UNKNOWN)
        assertEquals(listOf<Component>(first), requested)
    }

    private fun Item.firstFocusSelf() = apply { firstFocus { this } }

    @Test
    fun testBackgroundPressBringsFocusIntoThePage() {
        val item = Item("first").firstFocusSelf()
        val page = page(item).apply { focusOnBackgroundPress() }
        val press = MouseEvent(page, MouseEvent.MOUSE_PRESSED, 0L, 0, 1, 1, 1, false, MouseEvent.BUTTON1)
        withOwner(JPanel()) { page.dispatchEvent(press) }
        assertEquals(listOf<Component>(item), requested)

        requested.clear()
        withOwner(item) { page.dispatchEvent(press) }
        assertEquals(emptyList<Component>(), requested)
    }

    @Test
    fun testRestoredFocusFlagIsConsumedOrRolledBack() {
        val accepted = Item("accepted")
        val superseded = Item("superseded")
        val rejected =
            object : JPanel() {
                override fun requestFocusInWindow(): Boolean = false
            }

        assertTrue(requestRestoredFocus(accepted))
        assertTrue(consumeRestoredFocus(accepted))
        assertFalse(consumeRestoredFocus(accepted))

        assertTrue(requestRestoredFocus(accepted))
        assertTrue(requestRestoredFocus(superseded))
        assertTrue(consumeRestoredFocus(superseded))
        assertFalse(consumeRestoredFocus(accepted))

        assertTrue(requestRestoredFocus(accepted))
        assertFalse(requestRestoredFocus(rejected))
        assertTrue(consumeRestoredFocus(accepted))

        // A non-restored focus gain clears any stale pending restoration flag.
        assertTrue(requestRestoredFocus(accepted))
        assertFalse(consumeRestoredFocus(superseded))
        assertFalse(consumeRestoredFocus(accepted))
    }
}
