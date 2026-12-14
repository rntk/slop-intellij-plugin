package dev.insight.review.errors

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class CssConstructsTest : BasePlatformTestCase() {
    private fun scan(
        path: String,
        text: String,
    ): FileErrorHandling =
        runBlockingWithTimeout {
            ErrorHandlingAnalyzer(project)
                .analyze(listOf(codeFile(path, text)))
                .files
                .single()
        }

    private fun List<ErrorHandlingRange>.of(kind: ErrorHandlingKind) = filter { it.kind == kind }.map { it.startLine to it.label }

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

        val file = scan("src/app.css", code)
        assertNull(file.skippedReason)
        val ranges = file.ranges
        assertEquals(listOf(2 to "--accent", 4 to "@property"), ranges.of(ErrorHandlingKind.CUSTOM_PROPERTY))
        assertEquals(listOf(9 to "#header"), ranges.of(ErrorHandlingKind.ID_SELECTOR))
        assertEquals(listOf(10 to "!important"), ranges.of(ErrorHandlingKind.IMPORTANT))
        assertEquals(listOf(11 to "z-index"), ranges.of(ErrorHandlingKind.STACKING))
        assertEquals(listOf(10 to "var() fallback", 12 to "repeated display"), ranges.of(ErrorHandlingKind.FALLBACK))
        assertEquals(13, ranges.single { it.label == "repeated display" }.endLine)
        assertEquals(listOf(14 to "-webkit-"), ranges.of(ErrorHandlingKind.VENDOR_PREFIX))
        assertEquals(
            listOf(14 to "transition", 17 to "animation", 22 to "@keyframes"),
            ranges.of(ErrorHandlingKind.ANIMATION),
        )
        assertEquals(listOf(16 to "@media", 19 to "@supports"), ranges.of(ErrorHandlingKind.CONDITION))
        assertEquals(listOf(26 to "comment"), ranges.of(ErrorHandlingKind.COMMENT).map { it.first to "comment" })
    }
}
