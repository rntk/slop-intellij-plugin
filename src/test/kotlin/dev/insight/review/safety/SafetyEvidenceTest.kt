package dev.insight.review.safety

import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.LineSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyEvidenceTest {
    private fun source(content: String) =
        object : ReviewSource {
            override val path = "a.kt"
            override val absolutePath = "/p/a.kt"
            override val text = content
            override val fingerprint = "f"
            override val facts = emptyList<String>()
        }

    private val patch =
        """
        --- a/a.kt
        +++ b/a.kt
        @@ -10,3 +10,3 @@
         keep
        -checkAccess()
        +delete()
         end
        """.trimIndent() + "\n"

    private fun diff(patch: String) = ReviewFile("a.kt", "/p/a.kt", null, "modified", patch, "f")

    @Test fun unitsCoverEveryRowOnce() {
        for (count in listOf(1, 10, 3_000)) {
            val evidence = SafetyEvidence.of(source((1..count).joinToString("\n") { "val name$it = $it" }))!!
            assertEquals((1..count).toList(), evidence.units().flatMap { it.rows })
            assertEquals(evidence.rows, evidence.units().flatMap { it.lines })
        }
    }

    @Test fun patchRowsMapToTheLinesTheyShow() {
        val evidence = SafetyEvidence.of(diff(patch))!!
        assertEquals("delete()", evidence.rows[5].drop(1))
        assertEquals(SafetyLocation("a.kt", 11..11), evidence.location(6..6))
        assertEquals(SafetyLocation("a.kt", 11..11, LineSide.BEFORE), evidence.location(5..5))
        assertEquals(SafetyLocation("a.kt", 11..11), evidence.location(4..7))
        assertEquals(SafetyLocation("a.kt", 10..10), evidence.location(4..4))
        assertNull(evidence.location(1..3))
        assertEquals(true, evidence.touchesChange(5..5))
        assertEquals(false, evidence.touchesChange(4..4))
    }

    @Test fun blankFilesHaveNoEvidence() = assertNull(SafetyEvidence.of(source(" \n")))

    @Test fun keysSurviveLineShiftsAndRewording() {
        fun finding(
            line: Int,
            title: String,
            excerpt: String = "db.run(q)",
        ) = SafetyFinding(
            SafetySource.LLM,
            "model",
            "injection",
            title,
            "",
            SafetySeverity.HIGH,
            SafetyLocation("a.kt", line..line),
            excerpt,
        )
        val first = keyFindings(listOf(finding(3, "SQL injection"))).single().key
        assertEquals(first, keyFindings(listOf(finding(9, "Unsafe query", "  db.run(q)"))).single().key)
        assertNotEquals(first, keyFindings(listOf(finding(3, "SQL injection", "db.run(other)"))).single().key)
        val twice = keyFindings(listOf(finding(9, "b"), finding(3, "a")))
        assertEquals(3, (twice.map { it.key } + first).toSet().size)
        assertEquals(twice.map { it.key }, keyFindings(listOf(finding(12, "c"), finding(5, "d"))).map { it.key })
        val three = keyFindings(listOf(finding(3, "a"), finding(6, "new"), finding(9, "b")))
        assertTrue("a changed group reopens", three.none { it.key in twice.map { same -> same.key } })

        val sameRows = keyFindings(listOf(finding(3, "SQL injection"), finding(3, "Shell injection")))
        val reported = keyFindings(sameRows.map { it.finding }.reversed())
        assertEquals("the order of the answers does not matter", sameRows.toSet(), reported.toSet())
        val replaced = keyFindings(listOf(finding(3, "SQL injection"), finding(3, "Log injection")))
        assertNotEquals("another problem does not take over a key", sameRows[1].key, replaced[1].key)
        assertEquals(2, keyFindings(listOf(finding(3, "a"), finding(3, "a"))).map { it.key }.toSet().size)
    }

    @Test fun aScannerFindingWithoutCitedTextIsKnownByWhatItSays() {
        fun key(
            title: String,
            source: SafetySource = SafetySource.SCANNER,
            excerpt: String = "",
        ) = keyFindings(
            listOf(SafetyFinding(source, "s", "vulnerable", title, "", SafetySeverity.HIGH, SafetyLocation("pom.xml", null), excerpt)),
        ).single().key
        assertEquals(key("lodash is vulnerable"), key("lodash is vulnerable"))
        assertNotEquals(key("lodash is vulnerable"), key("log4j is vulnerable"))
        assertEquals("cited text is enough", key("a", excerpt = "x"), key("b", excerpt = "x"))
        // The text of a check has its probability, which changes between runs.
        assertEquals(key("a", SafetySource.CHECK), key("b", SafetySource.CHECK))
    }

    @Test fun earlierResultsStayUnlessEveryRowWasSentAgain() {
        fun coverage(
            sent: List<IntRange>,
            partial: List<IntRange> = emptyList(),
            missing: List<IntRange> = emptyList(),
        ) = SafetyCoverage("a.kt", 200, sent, partial, missing)
        val first = coverage(listOf(1..80), missing = listOf(81..200))
        val second = coverage(listOf(81..160), missing = listOf(1..80, 161..200))
        assertTrue(keepsEarlier(first, second))
        assertTrue("more rows, but not the same", keepsEarlier(first, coverage(listOf(41..200), missing = listOf(1..40))))
        assertTrue("only partly sent again", keepsEarlier(first, coverage(listOf(2..199), listOf(1..1), listOf(200..200))))
        assertFalse(keepsEarlier(first, coverage(listOf(1..100), missing = listOf(101..200))))
        assertFalse(keepsEarlier(first, coverage(listOf(1..200))))
        assertTrue(keepsEarlier(first, null))
        assertEquals(coverage(listOf(1..160), missing = listOf(161..200)), first.with(second))
        val cut = coverage(listOf(1..9), listOf(10..11), listOf(12..200))
        assertEquals(
            coverage(listOf(1..10), listOf(11..11), listOf(12..200)),
            cut.with(
                coverage(
                    listOf(10..10),
                    missing =
                        listOf(
                            1..9,
                            11..200,
                        ),
                ),
            ),
        )
    }
}
