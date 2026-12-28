package dev.insight.diff

import com.intellij.openapi.application.EDT
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.llm.Completion
import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewAtoms
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.ui.AtomsRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

@Suppress("ktlint:standard:function-naming")
class AtomsRunnerTest : BasePlatformTestCase() {
    fun `test resuming atoms run on unchanged snapshot skips extraction and decisions`() {
        val atom1 = ReviewAtom("src/a.kt#1", "src/a.kt", AtomKind.HUNK, "Hunk 1", 1..2, "@@ -1,1 +1,1 @@\n-a\n+b")
        val atom2 = ReviewAtom("src/a.kt#2", "src/a.kt", AtomKind.HUNK, "Hunk 2", 10..11, "@@ -10,1 +10,1 @@\n-c\n+d")
        val unit1 = AtomUnit.of(listOf(atom1))
        val unit2 = AtomUnit.of(listOf(atom2))
        val partial =
            AtomSummaries(
                listOf(unit1, unit2),
                mapOf(
                    unit1.id to dev.insight.review.Summary(listOf(SummarySegment("Changes a.", listOf(SummarySource.Rows(1, 2))))),
                ),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        try {
            val runner = AtomsRunner(project, scope) {}
            val file = file("src/a.kt")
            val stored = ReviewAtoms().apply { save(partial, mapOf(file.path to file.fingerprint)) }
            var extractCalls = 0
            var decisionCalls = 0
            val summarizedDiffs = mutableListOf<String>()
            var saved: AtomSummaries? = null
            val job =
                runner.start(
                    files = listOf(file),
                    stored = stored,
                    current = { true },
                    extract = {
                        extractCalls++
                        listOf(atom1, atom2)
                    },
                    prompts = { Prompts.BUNDLED },
                    completion = {
                        { request ->
                            summarizedDiffs += request.messages.last().content
                            Completion("Updates line.")
                        }
                    },
                    decisions = {
                        decisionCalls++
                        null
                    },
                    save = { saved = it },
                )!!
            PlatformTestUtil.waitWithEventsDispatching("Resumed atoms run should finish", { job.isCompleted }, 20)
            assertEquals(0, extractCalls)
            assertEquals(0, decisionCalls)
            assertEquals(1, summarizedDiffs.size)
            assertTrue(summarizedDiffs.single().contains("-c\n+d"))
            assertFalse(summarizedDiffs.single().contains("-a\n+b"))
            assertTrue(saved!!.complete)
        } finally {
            scope.cancel()
        }
    }

    fun `test a regeneration that fails before its first batch keeps the shown summaries`() {
        val atom = ReviewAtom("src/a.kt#1", "src/a.kt", AtomKind.HUNK, "Hunk 1", 1..2, "@@ -1,1 +1,1 @@\n-a\n+b")
        val unit = AtomUnit.of(listOf(atom))
        val complete =
            AtomSummaries(
                listOf(unit),
                mapOf(unit.id to dev.insight.review.Summary(listOf(SummarySegment("Changes a.", listOf(SummarySource.Rows(1, 2)))))),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        try {
            val runner = AtomsRunner(project, scope) {}
            val file = file("src/a.kt")
            val fingerprints = mapOf(file.path to file.fingerprint)
            val stored = ReviewAtoms().apply { save(complete, fingerprints) }
            val job =
                runner.start(
                    files = listOf(file),
                    stored = stored,
                    current = { true },
                    extract = { listOf(atom) },
                    prompts = { Prompts.BUNDLED },
                    completion = { { throw RuntimeException("offline") } },
                    decisions = { null },
                    fresh = true,
                    save = { stored.merge(it, fingerprints) },
                )!!
            PlatformTestUtil.waitWithEventsDispatching("Failed regeneration should finish", { job.isCompleted }, 20)
            assertTrue(stored.isCompleteFor(listOf(file)))
            assertEquals(complete.summary(unit.id), stored.summaries!!.summary(unit.id))
        } finally {
            scope.cancel()
        }
    }

    private fun file(path: String) = ReviewFile(path, "/project/$path", null, "modified", "-old\n+new\n", "1")
}
