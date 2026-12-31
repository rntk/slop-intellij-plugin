package dev.insight.review.safety

import dev.insight.model.CodeFile
import dev.insight.review.ReviewDiskCache
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafetyResultCacheTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun disk() = ReviewDiskCache(temp.root.toPath())

    private val file = CodeFile("a.kt", "/p/a.kt", "one\ntwo\n")
    private val other = CodeFile("b.kt", "/p/b.kt", "three\n")
    private val finding =
        SafetyFinding(
            SafetySource.LLM,
            "model",
            "injection",
            "Title",
            "Detail",
            SafetySeverity.HIGH,
            SafetyLocation("a.kt", 2..2),
            "two",
            score = 0.5,
            suggestion = "Fix",
            citedLinesSent = true,
        )
    private val complete = SafetyCoverage("a.kt", 2, listOf(1..2))
    private val partial = SafetyCoverage("a.kt", 2, listOf(1..1), missing = listOf(2..2))
    private val problem = SafetyProblem("Request failed", "a.kt", 2..2)

    @Test fun restoresByEvidenceAndConfiguration() =
        runBlockingWithTimeout {
            val run = SafetyRun(SafetySource.LLM, listOf(finding), coverage = listOf(partial), problems = listOf(problem))
            // b.kt has no coverage, so whether it was checked is unknown.
            SafetyResultCache(disk()).save(listOf(file, other), "config", "auth only", run)

            val restored = SafetyResultCache(disk()).restore(listOf(file, other), "config")
            assertEquals(mapOf("a.kt" to CachedSafetyFile(listOf(finding), partial, listOf(problem), "auth only")), restored)
            assertTrue(SafetyResultCache(disk()).restore(listOf(file), "other config").isEmpty())
            val edited = CodeFile("a.kt", "/p/a.kt", "one\nchanged\n")
            assertTrue(SafetyResultCache(disk()).restore(listOf(edited), "config").isEmpty())
        }

    @Test fun nothingSentIsNotSavedAndAPartialScanKeepsTheCompleteOne() =
        runBlockingWithTimeout {
            val cache = SafetyResultCache(disk())
            val unsent = SafetyCoverage("a.kt", 2, emptyList(), missing = listOf(1..2))
            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, coverage = listOf(unsent), cancelled = true))
            assertTrue(cache.restore(listOf(file), "c").isEmpty())

            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, listOf(finding), coverage = listOf(complete)))
            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, coverage = listOf(partial)))
            assertEquals(listOf(finding), cache.restore(listOf(file), "c").getValue("a.kt").findings)
        }

    @Test fun damagedEntriesAreIgnored() =
        runBlockingWithTimeout {
            val disk = disk()
            val cache = SafetyResultCache(disk)
            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, listOf(finding), coverage = listOf(complete)))
            val good = disk.results("safety") { it.getValue(ReviewDiskCache.SAFETY).values.single() }!!
            val damaged =
                listOf(
                    "{",
                    "[]",
                    "{}",
                    good.replace("\"HIGH\"", "\"SEVERE\""),
                    good.replace("\"title\"", "\"x\""),
                    good.replace("[1,2]", "[2,1]"),
                )
            for (text in damaged) {
                disk.results("safety", save = true) { results ->
                    val saved = results.getValue(ReviewDiskCache.SAFETY)
                    saved.keys.toList().forEach { saved[it] = text }
                }
                assertTrue(text, cache.restore(listOf(file), "c").isEmpty())
            }
        }

    @Test fun anInterruptedScanAddsItsFindingsToTheSavedOnes() =
        runBlockingWithTimeout {
            val cache = SafetyResultCache(disk())
            val new = finding.copy(title = "New", location = SafetyLocation("a.kt", 1..1), excerpt = "one")
            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, listOf(finding), coverage = listOf(complete)))
            repeat(2) {
                cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, listOf(new, finding), coverage = listOf(partial)))
            }
            val saved = cache.restore(listOf(file), "c").getValue("a.kt")
            assertEquals(listOf(finding, new), saved.findings)
            assertEquals(complete, saved.coverage)
            val (note) = saved.problems
            assertTrue(note.message.startsWith("Earlier results"))
            assertEquals(1, saved.problems.size)

            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, listOf(new), coverage = listOf(complete)))
            assertEquals(CachedSafetyFile(listOf(new), complete, emptyList(), ""), cache.restore(listOf(file), "c").getValue("a.kt"))
        }

    @Test fun aRescanOfOtherRowsJoinsTheSavedScan() =
        runBlockingWithTimeout {
            val cache = SafetyResultCache(disk())
            val new = finding.copy(title = "New")
            val rest = SafetyCoverage("a.kt", 2, listOf(2..2), missing = listOf(1..1))
            val first = finding.copy(location = SafetyLocation("a.kt", 1..1), excerpt = "one")
            cache.save(
                listOf(file),
                "c",
                "",
                SafetyRun(SafetySource.LLM, listOf(first), coverage = listOf(partial), problems = listOf(problem)),
            )
            cache.save(listOf(file), "c", "", SafetyRun(SafetySource.LLM, listOf(new), coverage = listOf(rest)))
            val saved = cache.restore(listOf(file), "c").getValue("a.kt")
            assertEquals(listOf(first, new), saved.findings)
            assertEquals(complete, saved.coverage)
            // The failed request was about rows that are sent now.
            assertTrue(problem !in saved.problems)
        }
}
