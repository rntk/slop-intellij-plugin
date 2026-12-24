package dev.insight.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SourceColumnsTest {
    @Test fun `columns near the viewport keep their editors`() {
        // 100 wide columns, viewport 300..500: columns 1 through 6 qualify.
        assertEquals((1..6).toList(), (0..9).filter { columnNearViewport(it, 100, 300, 500) })
    }
}
