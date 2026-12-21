package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Rectangle

class SectionLookupTest {
    // Sections at rows 10..19, 30..34 and 35..59, with a gap before the second.
    private val sections = listOf(Rectangle(0, 10, 5, 10), Rectangle(0, 30, 5, 5), Rectangle(0, 35, 5, 25))

    @Test
    fun `finds the section holding a row and nothing in gaps or outside`() {
        assertEquals(0, sections.sectionIndexAt(10.0) { it })
        assertEquals(0, sections.sectionIndexAt(19.9) { it })
        assertEquals(-1, sections.sectionIndexAt(20.0) { it })
        assertEquals(1, sections.sectionIndexAt(34.5) { it })
        assertEquals(2, sections.sectionIndexAt(35.0) { it })
        assertEquals(-1, sections.sectionIndexAt(9.9) { it })
        assertNull(sections.sectionAt(60.0) { it })
        assertNull(emptyList<Rectangle>().sectionAt(0.0) { it })
    }
}
