package dev.insight.canvas

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasEditorPoolTest {
    private class Card(
        override val id: String,
        val x: Int,
        override var hibernated: Boolean = false,
        override var busy: Boolean = false,
    ) : CanvasPooledCard {
        override val hasSourceEditor get() = !hibernated
        override val activeEditors get() = if (hibernated) 0 else 1
        override val canHibernate get() = id != CANVAS_ROOT && !busy

        override fun hibernateSource() {
            hibernated = true
        }

        override fun materializeSource() {
            hibernated = false
        }
    }

    private val root = Card(CANVAS_ROOT, 0)
    private val near = Card("near", 200, hibernated = true)
    private val far = Card("far", 50_000)
    private var held: String? = null
    private var changes = 0
    private val host =
        object : CanvasEditorPoolHost {
            override var ready = true
            override val cards = listOf(root, near, far)
            override var viewport = CanvasViewportRect(0, 0, 1000, 1000)
            override var current = emptySet<String>()

            override fun bounds(card: CanvasPooledCard) = CanvasCardBounds(card.id, (card as Card).x, 0, 100, 100)

            override fun holds(cardId: String) = cardId == held

            override fun changed() {
                changes++
            }
        }
    private val pool = CanvasEditorPool(host, limit = 2, target = 2)

    @After
    fun stop() = pool.dispose()

    @Test
    fun `editors follow the view, once each`() {
        assertFalse(pool.hasRoom)
        pool.reconcile()
        assertEquals(listOf(false, false, true), listOf(root, near, far).map { it.hibernated })
        pool.reconcile()
        assertEquals("Nothing changes the second time", 1, changes)
    }

    @Test
    fun `cards in use keep their editors out of view`() {
        host.current = setOf("far")
        pool.reconcile()
        assertFalse(far.hibernated)

        host.current = emptySet()
        far.busy = true
        pool.reconcile()
        assertFalse(far.hibernated)

        far.busy = false
        held = "far"
        pool.reconcile()
        assertFalse(far.hibernated)

        held = null
        far.hibernated = true
        pool.show(far)
        pool.reconcile()
        assertFalse("The reader asked for it", far.hibernated)
        pool.forget("far")
        pool.reconcile()
        assertTrue(far.hibernated)
    }

    @Test
    fun `nothing changes before the canvas is ready or sized`() {
        host.ready = false
        pool.reconcile()
        host.ready = true
        host.viewport = CanvasViewportRect(0, 0, 0, 0)
        pool.reconcile()
        assertTrue(near.hibernated)
        assertEquals(0, changes)
    }

    @Test
    fun `a hidden tab pauses every editor that can be, and brings back those in view`() {
        held = "far"
        near.hibernated = false
        pool.setTabSelected(false)
        assertTrue(pool.hiddenHibernateScheduled)
        pool.hibernateHidden()
        assertEquals(listOf(false, true, false), listOf(root, near, far).map { it.hibernated })
        assertFalse(pool.hiddenHibernateScheduled)

        pool.reconcile()
        assertTrue("A hidden canvas shows no editors", near.hibernated)
        assertFalse("The held editor plans nothing", pool.hiddenHibernateScheduled)
        held = null
        pool.reconcile()
        assertTrue("It does once released", pool.hiddenHibernateScheduled)

        pool.setTabSelected(true)
        assertFalse(pool.hiddenHibernateScheduled)
        assertFalse(near.hibernated)
        assertTrue(far.hibernated)
    }

    @Test
    fun `a disposed pool plans nothing more`() {
        pool.dispose()
        pool.setTabSelected(false)
        assertFalse(pool.hiddenHibernateScheduled)
    }
}
