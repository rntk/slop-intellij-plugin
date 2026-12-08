package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffFlowChartLogicTest {
    @Test
    fun `node line joins kind and name, location and change`() {
        assertEquals("function login · src/Auth.kt:3 · added", flowNodeLine("FUNCTION", "login", "src/Auth.kt:3", "added"))
        assertEquals("method run · unchanged", flowNodeLine("METHOD", "run", "", "unchanged"))
    }

    @Test
    fun `stamps are unchanged only when every file still has its stamp`() {
        val stamps = mapOf("/a" to 1L, "/b" to 2L)
        assertTrue(stampsUnchanged(stamps) { stamps[it] })
        assertFalse(stampsUnchanged(stamps) { if (it == "/b") 3L else 1L })
        assertFalse(stampsUnchanged(stamps) { if (it == "/b") null else 1L })
        assertTrue(stampsUnchanged(emptyMap()) { null })
    }
}
