package dev.insight.review.constructs

import com.intellij.testFramework.fixtures.BasePlatformTestCase

@Suppress("ktlint:standard:function-naming")
class CssConstructsTest : BasePlatformTestCase() {
    fun `test CSS styling, conditions and fallbacks`() {
        val code =
            """
            :root {
              --accent: #c00;
            }
            @property --gap {
              syntax: '<length>';
              inherits: false;
              initial-value: 4px;
            }
            #header .title {
              color: var(--accent, red) !important;
              z-index: 10;
              display: block;
              display: grid;
              -webkit-transition: color 1s;
            }
            @media (min-width: 768px) {
              .menu { animation: pulse 2s; }
            }
            @supports (display: grid) {
              .grid { display: grid; }
            }
            @keyframes pulse {
              from { opacity: 0; }
              to { opacity: 1; }
            }
            /* trailing note */
            """.trimIndent() + "\n"

        val file = scanConstructs(project, "src/app.css", code)
        assertNull(file.skippedReason)
        val ranges = file.ranges
        assertEquals(listOf(2 to "--accent", 4 to "@property"), ranges.startsAndLabels(ConstructKind.CUSTOM_PROPERTY))
        assertEquals(listOf(9 to "#header"), ranges.startsAndLabels(ConstructKind.ID_SELECTOR))
        assertEquals(listOf(10 to "!important"), ranges.startsAndLabels(ConstructKind.IMPORTANT))
        assertEquals(listOf(11 to "z-index"), ranges.startsAndLabels(ConstructKind.STACKING))
        assertEquals(listOf(10 to "var() fallback", 12 to "repeated display"), ranges.startsAndLabels(ConstructKind.FALLBACK))
        assertEquals(13, ranges.single { it.label == "repeated display" }.endLine)
        assertEquals(listOf(14 to "-webkit-"), ranges.startsAndLabels(ConstructKind.VENDOR_PREFIX))
        assertEquals(
            listOf(14 to "transition", 17 to "animation", 22 to "@keyframes"),
            ranges.startsAndLabels(ConstructKind.ANIMATION),
        )
        assertEquals(listOf(16 to "@media", 19 to "@supports"), ranges.startsAndLabels(ConstructKind.CONDITION))
        assertEquals(listOf(26), ranges.startsAndLabels(ConstructKind.COMMENT).map { it.first })
    }
}
