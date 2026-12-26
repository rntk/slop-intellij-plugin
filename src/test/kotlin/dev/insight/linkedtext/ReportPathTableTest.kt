package dev.insight.linkedtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReportPathTableTest {
    private val table =
        ReportPathTable.of(
            listOf(
                ResolvedEntry("app/src/Main.kt", "/p/app/src/Main.kt", false),
                ResolvedEntry("lib/main.kt", null, false),
                ResolvedEntry("Main.kt", null, false),
            ),
            emptySet(),
            naturalOrder(),
        )

    @Test fun `lookup prefers the exact case, by key and by absolute path`() {
        assertEquals(listOf("app/src/Main.kt"), table.lookup("app/src/Main.kt"))
        assertEquals(listOf("app/src/Main.kt"), table.lookup("APP/src/main.kt"))
        assertEquals(listOf("app/src/Main.kt"), table.lookupAbsolute("/P/app/src/main.kt"))
        assertNull(table.lookup("other.kt"))
        assertNull(table.exactKey("main.kt"))
    }

    @Test fun `suffix matches whole segments and prefers the exact case`() {
        assertEquals(listOf("Main.kt", "app/src/Main.kt"), table.bySuffix("Main.kt"))
        assertEquals(listOf("lib/main.kt"), table.bySuffix("main.kt"))
        assertEquals(listOf("app/src/Main.kt"), table.bySuffix("SRC/MAIN.KT"))
        assertEquals(emptyList<String>(), table.bySuffix("rc/Main.kt"))
    }

    @Test fun `an overlay adds keys without changing its base`() {
        val extended = table.overlaid(listOf("aaa/Main.kt"), mapOf("aaa/Main.kt" to "/p/aaa/Main.kt"), naturalOrder())

        assertEquals(listOf("Main.kt", "aaa/Main.kt", "app/src/Main.kt"), extended.bySuffix("Main.kt"))
        assertEquals("aaa/Main.kt", extended.keyForAbsolute("/p/aaa/Main.kt"))
        assertEquals(4, extended.size)
        assertEquals(3, table.size)
        assertNull(table.absolutePathFor("aaa/Main.kt"))
    }
}
