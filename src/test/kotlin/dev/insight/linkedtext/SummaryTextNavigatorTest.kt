package dev.insight.linkedtext

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class SummaryTextNavigatorTest : BasePlatformTestCase() {
    fun testASummaryPrefersItsOwnFileThenTheOnlyMatchAmongItsEntryOrScope() {
        val navigator =
            summaryTextNavigator(project, "src/A.kt", listOf("lib/B.kt"), listOf("src/A.kt", "lib/B.kt", "x/C.kt"), false) { _, _, _ ->
                null
            }

        assertEquals("src/A.kt", navigator.defaultFile())
        assertEquals(listOf("src/A.kt", "lib/B.kt", "x/C.kt"), navigator.contextFiles())
        assertEquals("src/A.kt", navigator.preferredFile(listOf("y/A.kt", "src/A.kt")))
        assertEquals("lib/B.kt", navigator.preferredFile(listOf("y/B.kt", "lib/B.kt")))
        assertEquals("x/C.kt", navigator.preferredFile(listOf("y/C.kt", "x/C.kt")))
        assertNull(navigator.preferredFile(listOf("y/D.kt", "z/D.kt")))
    }
}
