package dev.insight.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JLabel
import javax.swing.JPanel

class TranscriptRowsTest {
    private val panel = JPanel()
    private val rows = TranscriptRows<String>(panel)
    private var created = 0

    private fun sync(
        items: List<String>,
        trailing: List<JLabel> = emptyList(),
        reset: Boolean = false,
    ) = rows.sync(items, trailing, reset) {
        created++
        JLabel(it)
    }

    private fun texts() = panel.components.map { (it as JLabel).text }

    @Test
    fun `appending a message creates only its row`() {
        sync(listOf("a", "b"))
        val first = panel.getComponent(0)
        sync(listOf("a", "b", "c"))
        assertEquals(listOf("a", "b", "c"), texts())
        assertEquals(3, created)
        assertSame(first, panel.getComponent(0))
    }

    @Test
    fun `a changed message replaces its row and the rows after it`() {
        sync(listOf("a", "b", "c"))
        sync(listOf("a", "B", "c"))
        assertEquals(listOf("a", "B", "c"), texts())
        assertEquals(5, created)
    }

    @Test
    fun `an unchanged transcript reports no change and keeps the trailing row last`() {
        val busy = JLabel("busy")
        assertTrue(sync(listOf("a"), listOf(busy)))
        assertFalse(sync(listOf("a"), listOf(busy)))
        assertTrue(sync(listOf("a", "b"), listOf(busy)))
        assertEquals(listOf("a", "b", "busy"), texts())
        assertTrue(sync(listOf("a", "b")))
        assertEquals(listOf("a", "b"), texts())
        assertEquals(2, created)
    }

    @Test
    fun `reset and clear recreate every row`() {
        sync(listOf("a"))
        val first = panel.getComponent(0)
        sync(listOf("a"), reset = true)
        assertNotSame(first, panel.getComponent(0))
        rows.clear()
        assertEquals(0, panel.componentCount)
        sync(listOf("a"))
        assertEquals(3, created)
    }
}
