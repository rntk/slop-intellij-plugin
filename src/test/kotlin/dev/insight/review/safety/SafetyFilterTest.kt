package dev.insight.review.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyFilterTest {
    private fun keyed(
        key: String,
        severity: SafetySeverity,
        path: String,
        source: SafetySource = SafetySource.SCANNER,
        changed: Boolean? = null,
    ) = KeyedFinding(
        key,
        SafetyFinding(source, "tool", "rule-$key", "Title $key", "", severity, SafetyLocation(path, 1..1), onChangedLine = changed),
    )

    private val findings =
        listOf(
            keyed("low", SafetySeverity.LOW, "a.kt", changed = true),
            keyed("unrated", SafetySeverity.UNRATED, "b.kt", SafetySource.CHECK),
            keyed("high", SafetySeverity.HIGH, "c.kt", SafetySource.LLM, changed = false),
            keyed("gone", SafetySeverity.CRITICAL, "d.kt"),
        )
    private val dismissals = mapOf("gone" to SafetyDismissal(null, 1))

    private fun keys(filter: SafetyFilter) = filterSafetyFindings(findings, dismissals, filter).items.map { it.key }

    @Test fun filtersAndSorts() {
        assertEquals(listOf("high", "low", "unrated"), keys(SafetyFilter()))
        assertEquals(listOf("low", "unrated", "high"), keys(SafetyFilter(order = SafetyOrder.FILE)))
        assertEquals(listOf("gone"), keys(SafetyFilter(triage = SafetyTriageView.DISMISSED)))
        assertEquals(listOf("low", "unrated"), keys(SafetyFilter(changedOnly = true)))
        assertEquals(listOf("low", "unrated"), keys(SafetyFilter(files = setOf("a.kt", "b.kt", "d.kt"))))
        assertEquals(listOf("high"), keys(SafetyFilter(sources = setOf(SafetySource.LLM))))
        assertEquals(listOf("low"), keys(SafetyFilter(search = " A.KT  title ")))
        assertEquals(listOf("high", "unrated"), keys(SafetyFilter(severities = severitiesAtLeast(SafetySeverity.MEDIUM))))
        assertTrue(SafetySeverity.UNRATED !in severitiesAtLeast(SafetySeverity.INFO, includeUnrated = false))
    }

    @Test fun countsEachFacetWithTheOthersApplied() {
        val result = filterSafetyFindings(findings, dismissals, SafetyFilter(sources = setOf(SafetySource.LLM)))
        assertEquals(4, result.total)
        assertEquals(1, result.counts.sources.getValue(SafetySource.SCANNER))
        assertEquals(0, result.counts.severities.getValue(SafetySeverity.LOW))
        assertEquals(1, result.counts.severities.getValue(SafetySeverity.HIGH))
        assertEquals(0, result.counts.triage.getValue(SafetyTriageView.DISMISSED))
        assertEquals(1, result.counts.triage.getValue(SafetyTriageView.ALL))
        assertEquals(0, result.counts.changedOnly)
    }
}
